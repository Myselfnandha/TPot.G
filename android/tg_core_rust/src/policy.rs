//! Phase 6.3 — Intelligent Adaptive Playback Policy.
//!
//! Pure recommendation engine that combines network estimation (`telemetry.rs`),
//! media consumption estimation, playback buffer state, and scheduler state into
//! a coherent `AdaptivePolicyRecommendation`.
//!
//! IMPORTANT: This module NEVER mutates ExoPlayer, Media3 `LoadControl`, or
//! `StreamEngine` state directly. Callers apply recommendations only when
//! dynamic control is explicitly enabled.

use serde::Serialize;
use std::time::{Duration, Instant};

use crate::telemetry::{NetworkCondition, NetworkEstimate, RollingWindow, DEFAULT_SAMPLE_WINDOW};

const CONSUMPTION_ALPHA: f64 = 0.25;
const MIN_CONSUMPTION_SAMPLES: u64 = 3;
const VBR_SPREAD_RATIO_THRESHOLD: f64 = 1.35;
const DEFAULT_POLICY_MIN_DWELL_SECS: u64 = 3;

/// High-level playback policy mode covering all 10 Phase 6.3 scenarios (A–J).
#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize)]
#[serde(rename_all = "SCREAMING_SNAKE_CASE")]
pub enum PlaybackState {
    InitialStartup,
    Normal,
    LowBuffer,
    HighBitrate,
    NetworkDegradation,
    SevereInterruption,
    Recovery,
    Paused,
    Resuming,
    Seeking,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize)]
#[serde(rename_all = "SCREAMING_SNAKE_CASE")]
pub enum RecoveryMode {
    None,
    Cautious,
    Aggressive,
    Hold,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize)]
#[serde(rename_all = "SCREAMING_SNAKE_CASE")]
pub enum PolicyConfidence {
    Low,
    Medium,
    High,
}

/// Snapshot of observed and declared media consumption.
#[derive(Clone, Debug, Default, Serialize)]
pub struct MediaConsumptionSnapshot {
    /// Smoothed observed consumption rate in bytes/sec (at 1.0x speed).
    pub observed_ewma_bps: f64,
    /// 95th percentile observed consumption rate in bytes/sec (captures VBR peaks).
    pub observed_p95_bps: f64,
    /// Declared average bitrate converted to bytes/sec, if provided by container/metadata.
    pub declared_bps: Option<f64>,
    /// Effective consumption rate in bytes/sec after VBR handling and `playback_speed`.
    pub effective_bps: f64,
    /// Active playback speed multiplier (clamped to `[0.25, 4.0]`).
    pub playback_speed: f64,
    /// True when rolling P95/P50 spread indicates variable-bitrate content.
    pub is_vbr: bool,
    /// Total observed consumption samples.
    pub samples: u64,
    /// Rolling window sample count.
    pub window_sample_count: usize,
    /// Recent rebuffer events observed by Android.
    pub recent_rebuffer_count: u32,
    /// Recent decoder stall events observed by Android.
    pub recent_decoder_stalls: u32,
}

/// Media-aware consumption estimator.
/// Uses observed consumption when available, treats declared bitrate as
/// supporting information, and detects VBR spikes using a bounded rolling window.
#[derive(Clone, Debug)]
pub struct MediaConsumptionEstimator {
    ewma_bps: f64,
    samples: u64,
    window: RollingWindow,
    declared_bps: Option<f64>,
    playback_speed: f64,
    recent_rebuffer_count: u32,
    recent_decoder_stalls: u32,
}

impl Default for MediaConsumptionEstimator {
    fn default() -> Self {
        Self::new(DEFAULT_SAMPLE_WINDOW)
    }
}

impl MediaConsumptionEstimator {
    pub fn new(window_capacity: usize) -> Self {
        Self {
            ewma_bps: 0.0,
            samples: 0,
            window: RollingWindow::new(window_capacity),
            declared_bps: None,
            playback_speed: 1.0,
            recent_rebuffer_count: 0,
            recent_decoder_stalls: 0,
        }
    }

    /// Sets declared average bitrate in **bits per second** (converted to bytes/sec internally).
    pub fn set_declared_bitrate_bits_per_sec(&mut self, bits_per_sec: Option<u64>) {
        self.declared_bps = bits_per_sec.filter(|&b| b > 0).map(|b| (b as f64) / 8.0);
    }

    pub fn set_playback_speed(&mut self, speed: f64) {
        if speed.is_finite() {
            self.playback_speed = speed.clamp(0.25, 4.0);
        }
    }

    pub fn record_rebuffer(&mut self) {
        self.recent_rebuffer_count = self.recent_rebuffer_count.saturating_add(1);
    }

    pub fn record_decoder_stall(&mut self) {
        self.recent_decoder_stalls = self.recent_decoder_stalls.saturating_add(1);
    }

    pub fn clear_recent_stalls(&mut self) {
        self.recent_rebuffer_count = 0;
        self.recent_decoder_stalls = 0;
    }

    /// Records bytes consumed over `duration_ms` while playing at `playback_speed`.
    /// Normalizes stored samples to 1.0x speed so speed changes do not distort the
    /// underlying media bitrate estimate.
    pub fn record_consumption(&mut self, bytes: usize, duration_ms: u64, playback_speed: f64) {
        if bytes == 0 || duration_ms == 0 {
            return;
        }
        let speed = if playback_speed.is_finite() {
            playback_speed.clamp(0.25, 4.0)
        } else {
            1.0
        };
        self.playback_speed = speed;
        let media_secs = (duration_ms as f64 / 1000.0) * speed;
        if media_secs <= 0.0 {
            return;
        }
        let raw_bps_1x = (bytes as f64) / media_secs;
        if !raw_bps_1x.is_finite() || raw_bps_1x <= 0.0 {
            return;
        }
        if self.samples == 0 {
            self.ewma_bps = raw_bps_1x;
        } else {
            self.ewma_bps =
                CONSUMPTION_ALPHA * raw_bps_1x + (1.0 - CONSUMPTION_ALPHA) * self.ewma_bps;
        }
        self.samples += 1;
        self.window.push(raw_bps_1x);
    }

    pub fn snapshot(&self) -> MediaConsumptionSnapshot {
        let p50 = self.window.percentile(50.0).unwrap_or(0.0);
        let p95 = self.window.percentile(95.0).unwrap_or(0.0);
        let is_vbr = self.samples >= MIN_CONSUMPTION_SAMPLES
            && p50 > 0.0
            && (p95 / p50) >= VBR_SPREAD_RATIO_THRESHOLD;

        let base_1x_bps = if self.samples >= MIN_CONSUMPTION_SAMPLES {
            let observed = if is_vbr {
                // Blend P95 for VBR safety without over-inflating to a single spike.
                0.6 * self.ewma_bps + 0.4 * p95
            } else {
                self.ewma_bps
            };
            match self.declared_bps {
                Some(decl) => observed.max(decl * 0.9),
                None => observed,
            }
        } else if self.samples > 0 {
            match self.declared_bps {
                Some(decl) => self.ewma_bps.max(decl),
                None => self.ewma_bps,
            }
        } else {
            self.declared_bps.unwrap_or(0.0)
        };

        let round1 = |v: f64| (v * 10.0).round() / 10.0;
        MediaConsumptionSnapshot {
            observed_ewma_bps: round1(self.ewma_bps),
            observed_p95_bps: round1(p95),
            declared_bps: self.declared_bps.map(round1),
            effective_bps: round1(base_1x_bps * self.playback_speed),
            playback_speed: self.playback_speed,
            is_vbr,
            samples: self.samples,
            window_sample_count: self.window.len(),
            recent_rebuffer_count: self.recent_rebuffer_count,
            recent_decoder_stalls: self.recent_decoder_stalls,
        }
    }
}

/// Snapshot of Android/Media3 playback buffer state.
#[derive(Clone, Debug, Default, Serialize)]
pub struct PlaybackBufferSnapshot {
    pub position_ms: u64,
    pub buffered_ms: u64,
    pub buffer_ahead_ms: u64,
    pub is_buffering: bool,
    pub is_loading: bool,
    pub rebuffer_count: u32,
    pub decoder_stall_count: u32,
}

/// Snapshot of Rust scheduler queue and concurrency state.
#[derive(Clone, Debug, Serialize)]
pub struct SchedulerSnapshot {
    pub in_flight_requests: usize,
    pub p0_waiting: usize,
    pub queued_prefetch: usize,
    pub max_concurrency: usize,
}

impl Default for SchedulerSnapshot {
    fn default() -> Self {
        Self {
            in_flight_requests: 0,
            p0_waiting: 0,
            queued_prefetch: 0,
            max_concurrency: 4,
        }
    }
}

/// Output recommendation produced by `AdaptivePlaybackPolicy`.
#[derive(Clone, Debug, Serialize)]
pub struct AdaptivePolicyRecommendation {
    pub effective_mode: PlaybackState,
    pub startup_buffer_target_ms: u64,
    pub rebuffer_recovery_target_ms: u64,
    pub normal_buffer_target_ms: u64,
    pub max_buffer_target_ms: u64,
    pub prefetch_page_depth: usize,
    pub recommended_concurrency: usize,
    pub request_timeout_secs: u64,
    pub recovery_mode: RecoveryMode,
    /// `0` = P0 (playback-critical), `1` = P1 (sequential playback).
    pub critical_priority: u8,
    pub confidence: PolicyConfidence,
    pub confidence_score: f64,
    /// `network_ewma_bps / effective_consumption_bps` when both are known.
    pub bandwidth_headroom_ratio: Option<f64>,
    /// Estimated milliseconds before buffer exhaustion when consumption exceeds network.
    pub estimated_time_to_exhaustion_ms: Option<u64>,
    pub rationale: &'static str,
}

/// Pure adaptive policy engine with hysteresis / minimum dwell guard.
#[derive(Clone, Debug)]
pub struct AdaptivePlaybackPolicy {
    min_dwell: Duration,
    last_mode: Option<PlaybackState>,
    last_transition_at: Instant,
    last_recommendation: Option<AdaptivePolicyRecommendation>,
}

impl Default for AdaptivePlaybackPolicy {
    fn default() -> Self {
        Self::new(Duration::from_secs(DEFAULT_POLICY_MIN_DWELL_SECS))
    }
}

impl AdaptivePlaybackPolicy {
    pub fn new(min_dwell: Duration) -> Self {
        Self {
            min_dwell,
            last_mode: None,
            last_transition_at: Instant::now(),
            last_recommendation: None,
        }
    }

    pub fn evaluate(
        &mut self,
        network: &NetworkEstimate,
        buffer: &PlaybackBufferSnapshot,
        consumption: &MediaConsumptionSnapshot,
        scheduler: &SchedulerSnapshot,
        requested_state: PlaybackState,
    ) -> AdaptivePolicyRecommendation {
        self.evaluate_at(
            network,
            buffer,
            consumption,
            scheduler,
            requested_state,
            Instant::now(),
        )
    }

    pub fn evaluate_at(
        &mut self,
        network: &NetworkEstimate,
        buffer: &PlaybackBufferSnapshot,
        consumption: &MediaConsumptionSnapshot,
        scheduler: &SchedulerSnapshot,
        requested_state: PlaybackState,
        now: Instant,
    ) -> AdaptivePolicyRecommendation {
        let max_conc = scheduler.max_concurrency.max(1);
        let (confidence, confidence_score) = compute_confidence(network, consumption);

        let headroom = if network.throughput.samples > 0
            && !network.is_stale
            && network.throughput.ewma_bps > 0.0
            && consumption.effective_bps > 0.0
        {
            Some((network.throughput.ewma_bps / consumption.effective_bps * 100.0).round() / 100.0)
        } else {
            None
        };

        let time_to_exhaustion_ms = estimate_time_to_exhaustion_ms(
            buffer.buffer_ahead_ms,
            network.throughput.ewma_bps,
            consumption.effective_bps,
            network.is_stale,
        );

        let candidate_mode = classify_effective_mode(
            requested_state,
            network,
            buffer,
            headroom,
            time_to_exhaustion_ms,
        );

        // Apply hysteresis: safety-critical modes transition immediately;
        // ordinary mode switches respect `min_dwell`.
        let is_urgent = matches!(
            candidate_mode,
            PlaybackState::InitialStartup
                | PlaybackState::Seeking
                | PlaybackState::Resuming
                | PlaybackState::Paused
                | PlaybackState::SevereInterruption
                | PlaybackState::LowBuffer
        );

        let effective_mode = match self.last_mode {
            None => candidate_mode,
            Some(prev) if prev == candidate_mode => prev,
            Some(_) if is_urgent => candidate_mode,
            Some(_) if now.saturating_duration_since(self.last_transition_at) >= self.min_dwell => {
                candidate_mode
            }
            Some(prev) => prev,
        };

        if self.last_mode != Some(effective_mode) {
            self.last_mode = Some(effective_mode);
            self.last_transition_at = now;
        }

        let mut rec = build_recommendation(
            effective_mode,
            network,
            consumption,
            max_conc,
            confidence,
            confidence_score,
            headroom,
            time_to_exhaustion_ms,
        );

        // Protect P0: never allow speculative prefetch while P0 requests are waiting.
        if scheduler.p0_waiting > 0 {
            rec.prefetch_page_depth = 0;
            rec.critical_priority = 0;
        }

        // Conservative guard when telemetry confidence is low.
        if confidence == PolicyConfidence::Low
            && !matches!(
                effective_mode,
                PlaybackState::Paused | PlaybackState::Seeking | PlaybackState::SevereInterruption
            )
        {
            rec.prefetch_page_depth = rec.prefetch_page_depth.min(2);
            rec.recommended_concurrency = rec.recommended_concurrency.min(2.min(max_conc));
        }

        self.last_recommendation = Some(rec.clone());
        rec
    }
}

fn compute_confidence(
    network: &NetworkEstimate,
    consumption: &MediaConsumptionSnapshot,
) -> (PolicyConfidence, f64) {
    if network.is_stale || network.condition == NetworkCondition::Unknown {
        return (PolicyConfidence::Low, 0.25);
    }
    let net_score = (network.throughput.window_sample_count.min(12) as f64) / 12.0;
    let cons_score = if consumption.samples >= MIN_CONSUMPTION_SAMPLES {
        1.0
    } else if consumption.declared_bps.is_some() {
        0.65
    } else {
        0.3
    };
    let score = ((0.65 * net_score + 0.35 * cons_score) * 100.0).round() / 100.0;
    let level = if score >= 0.75 {
        PolicyConfidence::High
    } else if score >= 0.45 {
        PolicyConfidence::Medium
    } else {
        PolicyConfidence::Low
    };
    (level, score)
}

fn estimate_time_to_exhaustion_ms(
    buffer_ahead_ms: u64,
    network_bps: f64,
    consumption_bps: f64,
    is_stale: bool,
) -> Option<u64> {
    if is_stale || consumption_bps <= 0.0 || network_bps >= consumption_bps {
        return None;
    }
    let deficit_ratio = (consumption_bps - network_bps) / consumption_bps;
    if deficit_ratio <= 0.0 {
        return None;
    }
    Some(((buffer_ahead_ms as f64) / deficit_ratio).round() as u64)
}

fn classify_effective_mode(
    requested: PlaybackState,
    network: &NetworkEstimate,
    buffer: &PlaybackBufferSnapshot,
    headroom: Option<f64>,
    time_to_exhaustion_ms: Option<u64>,
) -> PlaybackState {
    // Explicit lifecycle states take precedence.
    if matches!(
        requested,
        PlaybackState::InitialStartup
            | PlaybackState::Seeking
            | PlaybackState::Resuming
            | PlaybackState::Paused
    ) {
        return requested;
    }

    if network.condition == NetworkCondition::Poor
        && (network.failure_rate >= 0.35 || buffer.is_buffering || buffer.buffer_ahead_ms < 2_000)
    {
        return PlaybackState::SevereInterruption;
    }

    if network.condition == NetworkCondition::Recovering || requested == PlaybackState::Recovery {
        return PlaybackState::Recovery;
    }

    if buffer.buffer_ahead_ms < 3_000 || time_to_exhaustion_ms.is_some_and(|tte| tte < 5_000) {
        return PlaybackState::LowBuffer;
    }

    if network.condition == NetworkCondition::Poor
        || network.condition == NetworkCondition::Unstable
        || headroom.is_some_and(|h| h < 1.15)
    {
        return PlaybackState::NetworkDegradation;
    }

    // High-bitrate mode when consumption is high or headroom is tight despite healthy network.
    let is_high_bitrate = headroom.is_some_and(|h| h < 2.0);
    if is_high_bitrate || requested == PlaybackState::HighBitrate {
        return PlaybackState::HighBitrate;
    }

    PlaybackState::Normal
}

#[allow(clippy::too_many_arguments)]
fn build_recommendation(
    mode: PlaybackState,
    network: &NetworkEstimate,
    consumption: &MediaConsumptionSnapshot,
    max_conc: usize,
    confidence: PolicyConfidence,
    confidence_score: f64,
    headroom: Option<f64>,
    time_to_exhaustion_ms: Option<u64>,
) -> AdaptivePolicyRecommendation {
    let base_timeout = ((network.latency.p95_ms.max(network.latency.ewma_ms) / 1000.0) * 3.5)
        .ceil()
        .clamp(8.0, 24.0) as u64;
    let vbr_bonus_ms: u64 = if consumption.is_vbr { 2_000 } else { 0 };

    let (
        startup_ms,
        rebuffer_ms,
        normal_ms,
        max_ms,
        prefetch_depth,
        concurrency,
        recovery_mode,
        priority,
        rationale,
    ) = match mode {
        PlaybackState::InitialStartup => (
            1_500 + vbr_bonus_ms / 2,
            4_000 + vbr_bonus_ms,
            20_000,
            60_000,
            2,
            max_conc.min(4),
            RecoveryMode::None,
            0,
            "initial startup keeps P0 priority with low startup threshold",
        ),
        PlaybackState::Seeking => (
            1_200,
            3_500,
            18_000,
            50_000,
            0,
            max_conc.min(3),
            RecoveryMode::None,
            0,
            "active seek retains P0 priority and disables speculative prefetch",
        ),
        PlaybackState::Resuming => (
            1_500 + vbr_bonus_ms / 2,
            4_000 + vbr_bonus_ms,
            20_000,
            60_000,
            1,
            max_conc.min(3),
            RecoveryMode::Cautious,
            0,
            "resume retains P0 priority with cautious lookahead",
        ),
        PlaybackState::Paused => (
            2_000,
            5_000,
            20_000,
            40_000,
            0,
            1,
            RecoveryMode::Hold,
            1,
            "paused playback halts speculative prefetch and minimizes concurrency",
        ),
        PlaybackState::Normal => {
            let (norm, max_b, depth, conc) = match network.condition {
                NetworkCondition::Excellent => (18_000, 45_000, 6, max_conc.min(4)),
                NetworkCondition::Good => (22_000, 60_000, 4, max_conc.min(3)),
                _ => (25_000, 60_000, 2, max_conc.min(2)),
            };
            (
                2_000 + vbr_bonus_ms / 2,
                5_000 + vbr_bonus_ms,
                norm + vbr_bonus_ms,
                max_b,
                depth,
                conc.max(1),
                RecoveryMode::None,
                1,
                "normal playback scales prefetch with headroom and network stability",
            )
        }
        PlaybackState::HighBitrate => (
            3_000 + vbr_bonus_ms,
            8_000 + vbr_bonus_ms,
            35_000 + vbr_bonus_ms,
            90_000,
            6,
            max_conc,
            RecoveryMode::None,
            1,
            "high-bitrate or tight-headroom media needs deeper forward buffer",
        ),
        PlaybackState::LowBuffer => (
            2_500,
            6_000 + vbr_bonus_ms,
            28_000 + vbr_bonus_ms,
            75_000,
            1,
            max_conc.min(3),
            RecoveryMode::Aggressive,
            0,
            "low buffer escalates to P0 and suppresses speculative prefetch",
        ),
        PlaybackState::NetworkDegradation => (
            3_500 + vbr_bonus_ms,
            9_000 + vbr_bonus_ms,
            35_000 + vbr_bonus_ms,
            90_000,
            1,
            max_conc.min(2),
            RecoveryMode::Cautious,
            0,
            "network degradation raises recovery buffer and caps concurrency",
        ),
        PlaybackState::SevereInterruption => (
            5_000 + vbr_bonus_ms,
            12_000 + vbr_bonus_ms,
            45_000 + vbr_bonus_ms,
            120_000,
            0,
            1,
            RecoveryMode::Aggressive,
            0,
            "severe interruption pauses prefetch and focuses single P0 recovery lane",
        ),
        PlaybackState::Recovery => (
            2_500 + vbr_bonus_ms / 2,
            6_000 + vbr_bonus_ms,
            28_000 + vbr_bonus_ms,
            75_000,
            2,
            max_conc.min(2),
            RecoveryMode::Cautious,
            0,
            "recovery gradually restarts lookahead with conservative concurrency",
        ),
    };

    AdaptivePolicyRecommendation {
        effective_mode: mode,
        startup_buffer_target_ms: startup_ms,
        rebuffer_recovery_target_ms: rebuffer_ms,
        normal_buffer_target_ms: normal_ms,
        max_buffer_target_ms: max_ms,
        prefetch_page_depth: prefetch_depth,
        recommended_concurrency: concurrency.clamp(1, max_conc),
        request_timeout_secs: base_timeout,
        recovery_mode,
        critical_priority: priority,
        confidence,
        confidence_score,
        bandwidth_headroom_ratio: headroom,
        estimated_time_to_exhaustion_ms: time_to_exhaustion_ms,
        rationale,
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::telemetry::NetworkEstimator;

    fn build_network(bytes: usize, rtt_ms: u64, count: usize, failures: usize) -> NetworkEstimate {
        let mut est = NetworkEstimator::with_config(64, 32, Duration::from_secs(0));
        let t0 = Instant::now();
        for i in 0..count {
            est.record_network_success_at(
                bytes,
                rtt_ms,
                t0 + Duration::from_millis((i as u64) * 50),
            );
        }
        for i in 0..failures {
            est.record_failure_at(t0 + Duration::from_secs(1 + i as u64));
        }
        est.snapshot_at(t0 + Duration::from_secs(1 + failures as u64))
    }

    fn build_consumption(bps_1x: usize, speed: f64, samples: usize) -> MediaConsumptionSnapshot {
        let mut c = MediaConsumptionEstimator::new(64);
        c.set_playback_speed(speed);
        for _ in 0..samples {
            c.record_consumption(bps_1x, 1_000, speed);
        }
        c.snapshot()
    }

    #[test]
    fn test_insufficient_and_stale_telemetry_yields_low_confidence_conservative_policy() {
        let mut policy = AdaptivePlaybackPolicy::default();
        let unknown_net = NetworkEstimator::new().snapshot();
        assert_eq!(unknown_net.condition, NetworkCondition::Unknown);
        assert!(unknown_net.is_stale);

        let rec = policy.evaluate(
            &unknown_net,
            &PlaybackBufferSnapshot {
                buffer_ahead_ms: 10_000,
                ..Default::default()
            },
            &MediaConsumptionSnapshot::default(),
            &SchedulerSnapshot {
                max_concurrency: 6,
                ..Default::default()
            },
            PlaybackState::Normal,
        );
        assert_eq!(rec.confidence, PolicyConfidence::Low);
        assert!(rec.prefetch_page_depth <= 2);
        assert!(rec.recommended_concurrency <= 2);
        assert_eq!(rec.bandwidth_headroom_ratio, None);
    }

    #[test]
    fn test_identical_network_produces_different_policies_for_low_vs_4k_media() {
        // ~4 MB/s network (512 KiB in 128 ms)
        let net = build_network(524_288, 128, 12, 0);
        let buf = PlaybackBufferSnapshot {
            buffer_ahead_ms: 12_000,
            ..Default::default()
        };
        let sched = SchedulerSnapshot {
            max_concurrency: 4,
            ..Default::default()
        };

        let low_media = build_consumption(500_000, 1.0, 6); // 0.5 MB/s -> ~8x headroom
        let uhd_media = build_consumption(3_000_000, 1.0, 6); // 3.0 MB/s -> ~1.33x headroom

        let mut p_low = AdaptivePlaybackPolicy::new(Duration::from_secs(0));
        let mut p_4k = AdaptivePlaybackPolicy::new(Duration::from_secs(0));
        let rec_low = p_low.evaluate(&net, &buf, &low_media, &sched, PlaybackState::Normal);
        let rec_4k = p_4k.evaluate(&net, &buf, &uhd_media, &sched, PlaybackState::Normal);

        assert_eq!(rec_low.effective_mode, PlaybackState::Normal);
        assert_eq!(rec_4k.effective_mode, PlaybackState::HighBitrate);
        assert!(rec_4k.normal_buffer_target_ms > rec_low.normal_buffer_target_ms);
        assert!(rec_4k.rebuffer_recovery_target_ms > rec_low.rebuffer_recovery_target_ms);
        assert!(
            rec_4k.bandwidth_headroom_ratio.unwrap() < rec_low.bandwidth_headroom_ratio.unwrap()
        );
    }

    #[test]
    fn test_poor_network_with_hd_media_and_exhaustion_estimate() {
        let net = build_network(262_144, 1_500, 10, 0); // ~0.17 MB/s (Poor)
        let hd = build_consumption(1_000_000, 1.0, 6); // 1.0 MB/s
        let mut policy = AdaptivePlaybackPolicy::new(Duration::from_secs(0));
        let rec = policy.evaluate(
            &net,
            &PlaybackBufferSnapshot {
                buffer_ahead_ms: 8_000,
                ..Default::default()
            },
            &hd,
            &SchedulerSnapshot::default(),
            PlaybackState::Normal,
        );
        assert_eq!(rec.effective_mode, PlaybackState::NetworkDegradation);
        assert_eq!(rec.critical_priority, 0);
        assert!(rec.prefetch_page_depth <= 1);
        assert!(rec.estimated_time_to_exhaustion_ms.is_some());
    }

    #[test]
    fn test_severe_interruption_and_recovery_policies() {
        let severe = build_network(131_072, 4_000, 6, 6);
        let mut policy = AdaptivePlaybackPolicy::new(Duration::from_secs(0));
        let rec_sev = policy.evaluate(
            &severe,
            &PlaybackBufferSnapshot {
                buffer_ahead_ms: 1_000,
                is_buffering: true,
                ..Default::default()
            },
            &build_consumption(1_000_000, 1.0, 6),
            &SchedulerSnapshot {
                max_concurrency: 4,
                ..Default::default()
            },
            PlaybackState::Normal,
        );
        assert_eq!(rec_sev.effective_mode, PlaybackState::SevereInterruption);
        assert_eq!(rec_sev.prefetch_page_depth, 0);
        assert_eq!(rec_sev.recommended_concurrency, 1);
        assert_eq!(rec_sev.recovery_mode, RecoveryMode::Aggressive);

        let mut rec_net = build_network(524_288, 100, 10, 0);
        rec_net.condition = NetworkCondition::Recovering;
        let rec_after = policy.evaluate(
            &rec_net,
            &PlaybackBufferSnapshot {
                buffer_ahead_ms: 6_000,
                ..Default::default()
            },
            &build_consumption(1_000_000, 1.0, 6),
            &SchedulerSnapshot {
                max_concurrency: 4,
                ..Default::default()
            },
            PlaybackState::Normal,
        );
        assert_eq!(rec_after.effective_mode, PlaybackState::Recovery);
        assert_eq!(rec_after.recovery_mode, RecoveryMode::Cautious);
        assert_eq!(rec_after.critical_priority, 0);
    }

    #[test]
    fn test_vbr_detection_and_playback_speed_scaling() {
        let mut est = MediaConsumptionEstimator::new(32);
        est.set_declared_bitrate_bits_per_sec(Some(8_000_000)); // 1 MB/s
        for i in 0..10 {
            let bytes = if i % 2 == 0 { 500_000 } else { 2_000_000 };
            est.record_consumption(bytes, 1_000, 1.0);
        }
        let s1 = est.snapshot();
        assert!(s1.is_vbr);
        assert!(s1.observed_p95_bps > s1.observed_ewma_bps);

        est.set_playback_speed(2.0);
        let s2 = est.snapshot();
        assert!((s2.effective_bps - s1.effective_bps * 2.0).abs() < 1.0);
    }

    #[test]
    fn test_pause_resume_seek_and_p0_waiting_suppress_prefetch() {
        let net = build_network(524_288, 60, 12, 0);
        let cons = build_consumption(800_000, 1.0, 6);
        let buf = PlaybackBufferSnapshot {
            buffer_ahead_ms: 15_000,
            ..Default::default()
        };
        let mut policy = AdaptivePlaybackPolicy::new(Duration::from_secs(0));

        let paused = policy.evaluate(
            &net,
            &buf,
            &cons,
            &SchedulerSnapshot {
                max_concurrency: 4,
                ..Default::default()
            },
            PlaybackState::Paused,
        );
        assert_eq!(paused.prefetch_page_depth, 0);
        assert_eq!(paused.recovery_mode, RecoveryMode::Hold);

        let resumed = policy.evaluate(
            &net,
            &buf,
            &cons,
            &SchedulerSnapshot {
                max_concurrency: 4,
                ..Default::default()
            },
            PlaybackState::Resuming,
        );
        assert_eq!(resumed.critical_priority, 0);

        let seeking = policy.evaluate(
            &build_network(131_072, 2_000, 6, 3),
            &buf,
            &cons,
            &SchedulerSnapshot {
                max_concurrency: 4,
                ..Default::default()
            },
            PlaybackState::Seeking,
        );
        assert_eq!(seeking.critical_priority, 0);
        assert_eq!(seeking.prefetch_page_depth, 0);

        // Even during Normal/Excellent playback, waiting P0 suppresses prefetch.
        let p0_busy = policy.evaluate(
            &net,
            &buf,
            &cons,
            &SchedulerSnapshot {
                p0_waiting: 1,
                max_concurrency: 4,
                ..Default::default()
            },
            PlaybackState::Normal,
        );
        assert_eq!(p0_busy.prefetch_page_depth, 0);
        assert_eq!(p0_busy.critical_priority, 0);
    }

    #[test]
    fn test_policy_hysteresis_prevents_oscillation_and_allows_urgent_escalation() {
        let t0 = Instant::now();
        let mut policy = AdaptivePlaybackPolicy::new(Duration::from_secs(3));
        let fast = build_network(524_288, 60, 12, 0);
        let cons = build_consumption(800_000, 1.0, 6);
        let buf = PlaybackBufferSnapshot {
            buffer_ahead_ms: 15_000,
            ..Default::default()
        };
        let sched = SchedulerSnapshot {
            max_concurrency: 4,
            ..Default::default()
        };

        let r1 = policy.evaluate_at(&fast, &buf, &cons, &sched, PlaybackState::Normal, t0);
        assert_eq!(r1.effective_mode, PlaybackState::Normal);

        // Non-urgent switch before dwell time stays in Normal.
        let r2 = policy.evaluate_at(
            &fast,
            &buf,
            &cons,
            &sched,
            PlaybackState::HighBitrate,
            t0 + Duration::from_secs(1),
        );
        assert_eq!(r2.effective_mode, PlaybackState::Normal);

        // After dwell time, switches cleanly.
        let r3 = policy.evaluate_at(
            &fast,
            &buf,
            &cons,
            &sched,
            PlaybackState::HighBitrate,
            t0 + Duration::from_secs(4),
        );
        assert_eq!(r3.effective_mode, PlaybackState::HighBitrate);

        // Urgent seeking always preempts immediately regardless of dwell.
        let r4 = policy.evaluate_at(
            &fast,
            &buf,
            &cons,
            &sched,
            PlaybackState::Seeking,
            t0 + Duration::from_secs(4) + Duration::from_millis(100),
        );
        assert_eq!(r4.effective_mode, PlaybackState::Seeking);
        assert_eq!(r4.critical_priority, 0);
    }
}
