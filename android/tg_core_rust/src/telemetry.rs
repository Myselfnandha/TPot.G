use serde::Serialize;
use std::collections::{BTreeMap, VecDeque};
use std::sync::atomic::{AtomicI64, AtomicU64, AtomicUsize, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Instant, SystemTime, UNIX_EPOCH};

const MAX_RECENT_ERRORS: usize = 20;
const MAX_ERROR_MSG_LEN: usize = 160;
pub const MAX_CONTEXT_INFO_LOGS: usize = 30;
pub const MAX_ERROR_LOGS: usize = 50;
const MAX_LOG_MSG_LEN: usize = 512;
const MAX_STACK_LEN: usize = 2048;

/// Bounded rolling sample window size for true percentile calculations.
pub const DEFAULT_SAMPLE_WINDOW: usize = 128;
/// Bounded rolling outcome window size for failure-rate estimation.
pub const DEFAULT_OUTCOME_WINDOW: usize = 32;
/// Maximum number of per-DC or per-account isolated estimators retained.
pub const MAX_DC_ESTIMATORS: usize = 16;
pub const MAX_ACCOUNT_ESTIMATORS: usize = 16;
/// Samples older than this are flagged as stale so policy falls back to conservative defaults.
pub const STALE_SAMPLE_THRESHOLD_SECS: u64 = 30;
/// Minimum dwell time before transitioning between network conditions.
pub const DEFAULT_MIN_DWELL_SECS: u64 = 5;
/// EWMA smoothing factor for throughput, latency, and jitter.
const ESTIMATOR_ALPHA: f64 = 0.25;
/// Minimum samples before initial network condition classification locks in.
const MIN_CLASSIFY_SAMPLES: u64 = 3;
/// Consecutive healthy classifications required to leave `RECOVERING`.
const RECOVERY_STREAK_REQUIRED: u32 = 3;
/// Consecutive degraded/changed classifications required to switch profile.
const TRANSITION_STREAK_REQUIRED: u32 = 2;

// Classification thresholds (MB/s = bytes/sec / (1024*1024)):
// - POOR: < 0.75 MB/s (6 Mbps), RTT > 3500ms, or >= 35% failure rate.
// - UNSTABLE: 15-35% failure rate, or jitter >= 250ms and >= 60% of EWMA RTT,
//   or heavy tail (p95 > 4000ms while EWMA < 2500ms).
// - EXCELLENT: >= 6.0 MB/s (48 Mbps), RTT <= 600ms, jitter <= 180ms, < 5% failures.
// - GOOD: healthy baseline between POOR/UNSTABLE and EXCELLENT.
pub const THRESHOLD_POOR_THROUGHPUT_MBS: f64 = 0.75;
pub const THRESHOLD_EXCELLENT_THROUGHPUT_MBS: f64 = 6.0;
pub const THRESHOLD_POOR_RTT_MS: f64 = 3_500.0;
pub const THRESHOLD_EXCELLENT_RTT_MS: f64 = 600.0;
pub const THRESHOLD_EXCELLENT_JITTER_MS: f64 = 180.0;
pub const THRESHOLD_UNSTABLE_JITTER_MS: f64 = 250.0;
pub const THRESHOLD_UNSTABLE_JITTER_RATIO: f64 = 0.60;
pub const THRESHOLD_POOR_FAILURE_RATE: f64 = 0.35;
pub const THRESHOLD_UNSTABLE_FAILURE_RATE: f64 = 0.15;
pub const THRESHOLD_EXCELLENT_FAILURE_RATE: f64 = 0.05;
pub const THRESHOLD_HEAVY_TAIL_P95_MS: f64 = 4_000.0;
pub const THRESHOLD_HEAVY_TAIL_EWMA_CEIL_MS: f64 = 2_500.0;

const BLOCKED_META_KEYS: &[&str] = &[
    "token",
    "bot_token",
    "access_token",
    "refresh_token",
    "auth",
    "authorization",
    "bearer",
    "cookie",
    "set-cookie",
    "secret",
    "password",
    "api_key",
    "api_hash",
    "session",
    "session_string",
    "phone",
    "phone_number",
    "email",
    "chat_id",
    "user_id",
    "peer_id",
    "from_id",
    "sender_id",
    "account_id",
    "owner_id",
    "channel_id",
    "path",
    "file_path",
    "url",
];

#[derive(Clone, Debug, Serialize, PartialEq, Eq)]
pub struct TelemetryContextInfo {
    pub ts_ms: u64,
    pub component: String,
    pub message: String,
}

#[derive(Clone, Debug, Serialize, PartialEq, Eq)]
pub struct TelemetryLogEntry {
    pub ts_ms: u64,
    pub level: String,
    pub component: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub error_code: Option<String>,
    pub message: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub stack: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub meta: Option<BTreeMap<String, serde_json::Value>>,
}

#[derive(Clone, Debug, Serialize, PartialEq, Eq)]
pub struct TelemetryLogsSnapshot {
    pub install_id: String,
    pub platform: &'static str,
    pub app_version: String,
    pub logs: Vec<TelemetryLogEntry>,
    pub context_info: Vec<TelemetryContextInfo>,
}

#[derive(Clone, Debug, Default, Serialize)]
pub struct DcTelemetry {
    pub dc_id: i32,
    pub chunks_served: u64,
    pub bytes_delivered: u64,
    pub total_latency_ms: u64,
    pub avg_latency_ms: f64,
    pub last_latency_ms: u64,
    pub timeouts: u64,
    pub retries: u64,
    pub errors: u64,
    pub runner_drops: u64,
    pub runner_recoveries: u64,
    pub dc_disconnects: u64,
    pub flood_waits: u64,
    pub last_flood_wait_secs: u64,
}

impl DcTelemetry {
    fn recompute_avg(&mut self) {
        self.avg_latency_ms = if self.chunks_served > 0 {
            ((self.total_latency_ms as f64) / (self.chunks_served as f64) * 10.0).round() / 10.0
        } else {
            0.0
        };
    }
}

#[derive(Clone, Debug, Serialize)]
pub struct TelemetryEvent {
    pub ts_ms: u64,
    pub dc_id: i32,
    pub kind: String,
    pub message: String,
}

#[derive(Clone, Copy, Debug, Default, PartialEq, Eq, Serialize)]
#[serde(rename_all = "SCREAMING_SNAKE_CASE")]
pub enum NetworkCondition {
    /// Insufficient or stale samples — not yet verified.
    #[default]
    Unknown,
    Excellent,
    Good,
    Unstable,
    Poor,
    Recovering,
}

/// Bounded rolling window for true nearest-rank / interpolated percentile
/// calculation. Never derived from EWMA.
#[derive(Clone, Debug)]
pub struct RollingWindow {
    samples: VecDeque<f64>,
    capacity: usize,
}

impl RollingWindow {
    pub fn new(capacity: usize) -> Self {
        let cap = capacity.max(1);
        Self {
            samples: VecDeque::with_capacity(cap),
            capacity: cap,
        }
    }

    pub fn push(&mut self, value: f64) {
        if !value.is_finite() || value < 0.0 {
            return;
        }
        while self.samples.len() >= self.capacity {
            self.samples.pop_front();
        }
        self.samples.push_back(value);
    }

    pub fn len(&self) -> usize {
        self.samples.len()
    }

    pub fn is_empty(&self) -> bool {
        self.samples.is_empty()
    }

    pub fn capacity(&self) -> usize {
        self.capacity
    }

    /// Computes linear-interpolated percentile for `p` in `[0.0, 100.0]`.
    pub fn percentile(&self, p: f64) -> Option<f64> {
        if self.samples.is_empty() {
            return None;
        }
        let mut sorted: Vec<f64> = self.samples.iter().copied().collect();
        sorted.sort_by(|a, b| a.partial_cmp(b).unwrap_or(std::cmp::Ordering::Equal));
        let clamped_p = p.clamp(0.0, 100.0) / 100.0;
        let idx = clamped_p * (sorted.len() - 1) as f64;
        let lo = idx.floor() as usize;
        let hi = idx.ceil() as usize;
        if lo == hi {
            Some(sorted[lo])
        } else {
            let frac = idx - lo as f64;
            Some(sorted[lo] + frac * (sorted[hi] - sorted[lo]))
        }
    }
}

#[derive(Clone, Debug, Default, Serialize)]
pub struct ThroughputSnapshot {
    /// Smoothed network throughput in bytes per second (excludes cache hits).
    pub ewma_bps: f64,
    /// Smoothed network throughput in MiB/s (`ewma_bps / (1024 * 1024)`).
    pub ewma_mbs: f64,
    /// 50th percentile raw throughput in bytes per second.
    pub p50_bps: f64,
    /// 95th percentile raw throughput in bytes per second.
    pub p95_bps: f64,
    /// 99th percentile raw throughput in bytes per second.
    pub p99_bps: f64,
    /// Most recent raw throughput sample in bytes per second.
    pub last_bps: f64,
    /// Total cumulative network fetches recorded.
    pub samples: u64,
    /// Number of raw samples currently retained in the rolling percentile window.
    pub window_sample_count: usize,
}

/// EWMA-based network throughput estimator with bounded rolling percentiles.
/// Callers must pass **network bytes only** (excluding RAM/disk/singleflight
/// cache hits).
#[derive(Clone, Debug)]
pub struct ThroughputEstimator {
    alpha: f64,
    ewma_bps: f64,
    last_bps: f64,
    samples: u64,
    window: RollingWindow,
}

impl Default for ThroughputEstimator {
    fn default() -> Self {
        Self::new(DEFAULT_SAMPLE_WINDOW, ESTIMATOR_ALPHA)
    }
}

impl ThroughputEstimator {
    pub fn new(window_capacity: usize, alpha: f64) -> Self {
        Self {
            alpha: alpha.clamp(0.01, 1.0),
            ewma_bps: 0.0,
            last_bps: 0.0,
            samples: 0,
            window: RollingWindow::new(window_capacity),
        }
    }

    /// Records one completed Telegram network fetch.
    /// `bytes` must exclude cache-hit deliveries. Zero-byte fetches are ignored.
    pub fn record_fetch(&mut self, bytes: usize, duration_ms: u64) {
        if bytes == 0 {
            return;
        }
        let secs = (duration_ms.max(1) as f64) / 1000.0;
        let raw_bps = (bytes as f64) / secs;
        self.record_bps(raw_bps);
    }

    pub fn record_bps(&mut self, raw_bps: f64) {
        if !raw_bps.is_finite() || raw_bps <= 0.0 {
            return;
        }
        let dampened = if self.samples >= MIN_CLASSIFY_SAMPLES && self.ewma_bps > 0.0 {
            let lo = (self.ewma_bps / 3.0).max(1.0);
            let hi = (self.ewma_bps * 3.0).max(1024.0);
            raw_bps.clamp(lo, hi)
        } else {
            raw_bps
        };
        if self.samples == 0 {
            self.ewma_bps = dampened;
        } else {
            self.ewma_bps = self.alpha * dampened + (1.0 - self.alpha) * self.ewma_bps;
        }
        self.last_bps = raw_bps;
        self.samples += 1;
        // Rolling window retains actual raw samples so P50/P95/P99 reflect real spread.
        self.window.push(raw_bps);
    }

    pub fn ewma_bps(&self) -> f64 {
        self.ewma_bps
    }

    pub fn ewma_mbs(&self) -> f64 {
        self.ewma_bps / (1024.0 * 1024.0)
    }

    pub fn samples(&self) -> u64 {
        self.samples
    }

    pub fn window_len(&self) -> usize {
        self.window.len()
    }

    pub fn snapshot(&self) -> ThroughputSnapshot {
        let round1 = |v: f64| (v * 10.0).round() / 10.0;
        ThroughputSnapshot {
            ewma_bps: round1(self.ewma_bps),
            ewma_mbs: ((self.ewma_mbs()) * 1000.0).round() / 1000.0,
            p50_bps: round1(self.window.percentile(50.0).unwrap_or(0.0)),
            p95_bps: round1(self.window.percentile(95.0).unwrap_or(0.0)),
            p99_bps: round1(self.window.percentile(99.0).unwrap_or(0.0)),
            last_bps: round1(self.last_bps),
            samples: self.samples,
            window_sample_count: self.window.len(),
        }
    }
}

#[derive(Clone, Debug, Default, Serialize)]
pub struct LatencySnapshot {
    pub ewma_ms: f64,
    pub jitter_ms: f64,
    pub p50_ms: f64,
    pub p95_ms: f64,
    pub p99_ms: f64,
    pub last_ms: u64,
    pub queue_wait_ewma_ms: f64,
    pub queue_wait_p50_ms: f64,
    pub queue_wait_p95_ms: f64,
    pub queue_wait_p99_ms: f64,
    pub samples: u64,
    /// Number of raw network RTT samples currently in the rolling percentile window.
    pub network_sample_count: usize,
    /// Number of raw queue-wait samples currently in the rolling percentile window.
    pub queue_wait_sample_count: usize,
}

/// EWMA-based network RTT and jitter estimator, keeping queue waiting time
/// strictly separate from network wire latency.
#[derive(Clone, Debug)]
pub struct LatencyEstimator {
    alpha: f64,
    ewma_ms: f64,
    jitter_ms: f64,
    last_ms: u64,
    samples: u64,
    network_window: RollingWindow,
    queue_wait_ewma_ms: f64,
    queue_wait_samples: u64,
    queue_wait_window: RollingWindow,
}

impl Default for LatencyEstimator {
    fn default() -> Self {
        Self::new(DEFAULT_SAMPLE_WINDOW, ESTIMATOR_ALPHA)
    }
}

impl LatencyEstimator {
    pub fn new(window_capacity: usize, alpha: f64) -> Self {
        Self {
            alpha: alpha.clamp(0.01, 1.0),
            ewma_ms: 0.0,
            jitter_ms: 0.0,
            last_ms: 0,
            samples: 0,
            network_window: RollingWindow::new(window_capacity),
            queue_wait_ewma_ms: 0.0,
            queue_wait_samples: 0,
            queue_wait_window: RollingWindow::new(window_capacity),
        }
    }

    /// Records pure MTProto network RPC latency (excluding semaphore/pacer wait).
    pub fn record_network_latency_ms(&mut self, elapsed_ms: u64) {
        let raw = elapsed_ms as f64;
        // Match existing DcRttState outlier damping so one extreme spike does
        // not corrupt EWMA.
        let dampened = if self.samples >= MIN_CLASSIFY_SAMPLES && self.ewma_ms > 0.0 {
            raw.min((self.ewma_ms * 3.0).max(5_000.0))
        } else {
            raw
        };
        if self.samples == 0 {
            self.ewma_ms = dampened;
            self.jitter_ms = 0.0;
        } else {
            let diff = (dampened - self.ewma_ms).abs();
            self.jitter_ms = self.alpha * diff + (1.0 - self.alpha) * self.jitter_ms;
            self.ewma_ms = self.alpha * dampened + (1.0 - self.alpha) * self.ewma_ms;
        }
        self.last_ms = elapsed_ms;
        self.samples += 1;
        self.network_window.push(raw);
    }

    /// Records local semaphore/pacer queue waiting duration separately from wire RTT.
    pub fn record_queue_wait_ms(&mut self, wait_ms: u64) {
        let raw = wait_ms as f64;
        if self.queue_wait_samples == 0 {
            self.queue_wait_ewma_ms = raw;
        } else {
            self.queue_wait_ewma_ms =
                self.alpha * raw + (1.0 - self.alpha) * self.queue_wait_ewma_ms;
        }
        self.queue_wait_samples += 1;
        self.queue_wait_window.push(raw);
    }

    pub fn ewma_ms(&self) -> f64 {
        self.ewma_ms
    }

    pub fn jitter_ms(&self) -> f64 {
        self.jitter_ms
    }

    pub fn samples(&self) -> u64 {
        self.samples
    }

    pub fn window_len(&self) -> usize {
        self.network_window.len()
    }

    pub fn snapshot(&self) -> LatencySnapshot {
        let round1 = |v: f64| (v * 10.0).round() / 10.0;
        LatencySnapshot {
            ewma_ms: round1(self.ewma_ms),
            jitter_ms: round1(self.jitter_ms),
            p50_ms: round1(self.network_window.percentile(50.0).unwrap_or(0.0)),
            p95_ms: round1(self.network_window.percentile(95.0).unwrap_or(0.0)),
            p99_ms: round1(self.network_window.percentile(99.0).unwrap_or(0.0)),
            last_ms: self.last_ms,
            queue_wait_ewma_ms: round1(self.queue_wait_ewma_ms),
            queue_wait_p50_ms: round1(self.queue_wait_window.percentile(50.0).unwrap_or(0.0)),
            queue_wait_p95_ms: round1(self.queue_wait_window.percentile(95.0).unwrap_or(0.0)),
            queue_wait_p99_ms: round1(self.queue_wait_window.percentile(99.0).unwrap_or(0.0)),
            samples: self.samples,
            network_sample_count: self.network_window.len(),
            queue_wait_sample_count: self.queue_wait_window.len(),
        }
    }
}

#[derive(Clone, Debug, Serialize)]
pub struct NetworkEstimate {
    pub condition: NetworkCondition,
    pub failure_rate: f64,
    pub transitions: u64,
    /// Whether the estimator has enough non-stale samples to trust `condition`.
    pub is_stale: bool,
    /// Milliseconds since the last network sample (None if no sample yet).
    pub last_sample_age_ms: Option<u64>,
    pub throughput: ThroughputSnapshot,
    pub latency: LatencySnapshot,
}

/// Combined throughput + latency + failure-rate estimator with hysteresis
/// and minimum dwell time to prevent oscillation between network profiles.
#[derive(Clone, Debug)]
pub struct NetworkEstimator {
    pub throughput: ThroughputEstimator,
    pub latency: LatencyEstimator,
    outcomes: VecDeque<bool>,
    outcome_capacity: usize,
    condition: NetworkCondition,
    initialized: bool,
    min_dwell: std::time::Duration,
    last_transition: Instant,
    last_sample_at: Option<Instant>,
    pending_condition: Option<NetworkCondition>,
    pending_streak: u32,
    transitions: u64,
}

impl Default for NetworkEstimator {
    fn default() -> Self {
        Self::new()
    }
}

impl NetworkEstimator {
    pub fn new() -> Self {
        Self::with_config(
            DEFAULT_SAMPLE_WINDOW,
            DEFAULT_OUTCOME_WINDOW,
            std::time::Duration::from_secs(DEFAULT_MIN_DWELL_SECS),
        )
    }

    pub fn with_config(
        sample_window: usize,
        outcome_window: usize,
        min_dwell: std::time::Duration,
    ) -> Self {
        let out_cap = outcome_window.max(1);
        Self {
            throughput: ThroughputEstimator::new(sample_window, ESTIMATOR_ALPHA),
            latency: LatencyEstimator::new(sample_window, ESTIMATOR_ALPHA),
            outcomes: VecDeque::with_capacity(out_cap),
            outcome_capacity: out_cap,
            condition: NetworkCondition::Unknown,
            initialized: false,
            min_dwell,
            last_transition: Instant::now(),
            last_sample_at: None,
            pending_condition: None,
            pending_streak: 0,
            transitions: 0,
        }
    }

    pub fn record_network_success(&mut self, bytes: usize, network_latency_ms: u64) {
        self.record_network_success_at(bytes, network_latency_ms, Instant::now());
    }

    pub fn record_network_success_at(
        &mut self,
        bytes: usize,
        network_latency_ms: u64,
        now: Instant,
    ) {
        self.throughput.record_fetch(bytes, network_latency_ms);
        self.latency.record_network_latency_ms(network_latency_ms);
        self.last_sample_at = Some(now);
        self.push_outcome(true);
        self.evaluate_condition_at(now);
    }

    pub fn record_queue_wait(&mut self, wait_ms: u64) {
        self.latency.record_queue_wait_ms(wait_ms);
    }

    pub fn record_failure(&mut self) {
        self.record_failure_at(Instant::now());
    }

    pub fn record_failure_at(&mut self, now: Instant) {
        self.last_sample_at = Some(now);
        self.push_outcome(false);
        self.evaluate_condition_at(now);
    }

    fn push_outcome(&mut self, ok: bool) {
        while self.outcomes.len() >= self.outcome_capacity {
            self.outcomes.pop_front();
        }
        self.outcomes.push_back(ok);
    }

    pub fn failure_rate(&self) -> f64 {
        if self.outcomes.is_empty() {
            return 0.0;
        }
        let fails = self.outcomes.iter().filter(|ok| !**ok).count();
        (fails as f64) / (self.outcomes.len() as f64)
    }

    pub fn condition(&self) -> NetworkCondition {
        self.condition
    }

    pub fn transitions(&self) -> u64 {
        self.transitions
    }

    /// Raw instantaneous classification before hysteresis.
    pub fn classify_raw(&self) -> NetworkCondition {
        let total_events = self.outcomes.len() as u64;
        if total_events < MIN_CLASSIFY_SAMPLES {
            return NetworkCondition::Unknown;
        }

        let failure_rate = self.failure_rate();
        let ewma_mbs = self.throughput.ewma_mbs();
        let ewma_rtt = self.latency.ewma_ms();
        let jitter = self.latency.jitter_ms();
        let p95_rtt = self.latency.network_window.percentile(95.0).unwrap_or(0.0);
        let has_tput = self.throughput.samples() > 0;
        let has_rtt = self.latency.samples() > 0;

        if failure_rate >= THRESHOLD_POOR_FAILURE_RATE
            || (has_tput && ewma_mbs < THRESHOLD_POOR_THROUGHPUT_MBS)
            || (has_rtt && ewma_rtt > THRESHOLD_POOR_RTT_MS)
        {
            return NetworkCondition::Poor;
        }

        let jitter_ratio = if ewma_rtt > 0.0 {
            jitter / ewma_rtt
        } else {
            0.0
        };
        let high_jitter = jitter >= THRESHOLD_UNSTABLE_JITTER_MS
            && jitter_ratio >= THRESHOLD_UNSTABLE_JITTER_RATIO;
        let heavy_tail = has_rtt
            && p95_rtt > THRESHOLD_HEAVY_TAIL_P95_MS
            && ewma_rtt < THRESHOLD_HEAVY_TAIL_EWMA_CEIL_MS;

        if failure_rate >= THRESHOLD_UNSTABLE_FAILURE_RATE || high_jitter || heavy_tail {
            return NetworkCondition::Unstable;
        }

        if has_tput
            && has_rtt
            && ewma_mbs >= THRESHOLD_EXCELLENT_THROUGHPUT_MBS
            && ewma_rtt <= THRESHOLD_EXCELLENT_RTT_MS
            && jitter <= THRESHOLD_EXCELLENT_JITTER_MS
            && failure_rate < THRESHOLD_EXCELLENT_FAILURE_RATE
        {
            return NetworkCondition::Excellent;
        }

        NetworkCondition::Good
    }

    pub fn evaluate_condition_at(&mut self, now: Instant) -> NetworkCondition {
        if (self.outcomes.len() as u64) < MIN_CLASSIFY_SAMPLES {
            return self.condition;
        }

        let raw = self.classify_raw();
        if !self.initialized {
            self.condition = raw;
            self.initialized = true;
            self.last_transition = now;
            self.pending_condition = None;
            self.pending_streak = 0;
            return self.condition;
        }

        if raw == self.condition {
            self.pending_condition = None;
            self.pending_streak = 0;
            return self.condition;
        }

        if self.pending_condition == Some(raw) {
            self.pending_streak = self.pending_streak.saturating_add(1);
        } else {
            self.pending_condition = Some(raw);
            self.pending_streak = 1;
        }

        let dwell_elapsed = now.duration_since(self.last_transition) >= self.min_dwell;
        if !dwell_elapsed {
            return self.condition;
        }

        let improving_from_degraded =
            matches!(
                self.condition,
                NetworkCondition::Poor | NetworkCondition::Unstable
            ) && matches!(raw, NetworkCondition::Good | NetworkCondition::Excellent);

        if improving_from_degraded {
            if self.pending_streak >= TRANSITION_STREAK_REQUIRED {
                self.condition = NetworkCondition::Recovering;
                self.last_transition = now;
                self.pending_condition = None;
                self.pending_streak = 0;
                self.transitions += 1;
            }
            return self.condition;
        }

        if self.condition == NetworkCondition::Recovering {
            let is_healthy = matches!(raw, NetworkCondition::Good | NetworkCondition::Excellent);
            if is_healthy {
                if self.pending_streak >= RECOVERY_STREAK_REQUIRED {
                    self.condition = raw;
                    self.last_transition = now;
                    self.pending_condition = None;
                    self.pending_streak = 0;
                    self.transitions += 1;
                }
            } else if self.pending_streak >= TRANSITION_STREAK_REQUIRED {
                self.condition = raw;
                self.last_transition = now;
                self.pending_condition = None;
                self.pending_streak = 0;
                self.transitions += 1;
            }
            return self.condition;
        }

        if self.pending_streak >= TRANSITION_STREAK_REQUIRED {
            self.condition = raw;
            self.last_transition = now;
            self.pending_condition = None;
            self.pending_streak = 0;
            self.transitions += 1;
        }
        self.condition
    }

    pub fn is_stale_at(&self, now: Instant) -> bool {
        match self.last_sample_at {
            None => true,
            Some(t) => {
                now.saturating_duration_since(t)
                    >= std::time::Duration::from_secs(STALE_SAMPLE_THRESHOLD_SECS)
            }
        }
    }

    pub fn snapshot(&self) -> NetworkEstimate {
        self.snapshot_at(Instant::now())
    }

    pub fn snapshot_at(&self, now: Instant) -> NetworkEstimate {
        let is_stale = self.is_stale_at(now);
        let last_sample_age_ms = self
            .last_sample_at
            .map(|t| now.saturating_duration_since(t).as_millis() as u64);
        let condition = if is_stale || (self.outcomes.len() as u64) < MIN_CLASSIFY_SAMPLES {
            NetworkCondition::Unknown
        } else {
            self.condition
        };
        NetworkEstimate {
            condition,
            failure_rate: (self.failure_rate() * 1000.0).round() / 1000.0,
            transitions: self.transitions,
            is_stale,
            last_sample_age_ms,
            throughput: self.throughput.snapshot(),
            latency: self.latency.snapshot(),
        }
    }
}

#[derive(Clone, Debug, Serialize)]
pub struct NetworkEstimatorSnapshot {
    pub global: NetworkEstimate,
    pub per_dc: BTreeMap<i32, NetworkEstimate>,
    pub per_account: BTreeMap<usize, NetworkEstimate>,
}

#[derive(Clone, Debug, Serialize)]
pub struct TelemetryMetrics {
    pub uptime_secs: u64,
    pub chunks_served: u64,
    pub bytes_delivered: u64,
    pub bytes_delivered_mb: f64,
    pub avg_latency_ms: f64,
    pub last_latency_ms: u64,
    pub timeouts: u64,
    pub retries: u64,
    pub errors: u64,
    pub runner_drops: u64,
    pub runner_recoveries: u64,
    pub dc_disconnects: u64,
    pub flood_waits: u64,
    pub last_flood_wait_secs: u64,
    pub ram_cache_hits: u64,
    pub disk_cache_hits: u64,
    pub singleflight_hits: u64,
    pub cache_misses: u64,
    pub cache_hit_ratio: f64,
    pub active_streams: usize,
    pub per_dc: Vec<DcTelemetry>,
    pub recent_errors: Vec<TelemetryEvent>,
    pub network: NetworkEstimatorSnapshot,
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize)]
pub struct ActiveStreamInfo {
    pub chat_id: String,
    pub message_id: i32,
}

pub struct ActiveStreamGuard {
    active_streams: Arc<AtomicUsize>,
    entry_id: Option<u64>,
    active_stream_entries: Arc<Mutex<Vec<(u64, ActiveStreamInfo)>>>,
}

impl Drop for ActiveStreamGuard {
    fn drop(&mut self) {
        let prev = self.active_streams.load(Ordering::Relaxed);
        if prev > 0 {
            let _ = self.active_streams.fetch_sub(1, Ordering::Relaxed);
        }
        if let Some(id) = self.entry_id {
            let mut guard = self
                .active_stream_entries
                .lock()
                .unwrap_or_else(|e| e.into_inner());
            if let Some(pos) = guard.iter().position(|(eid, _)| *eid == id) {
                guard.remove(pos);
            }
        }
    }
}

#[derive(Default)]
struct MutableTelemetry {
    per_dc: BTreeMap<i32, DcTelemetry>,
    recent_errors: VecDeque<TelemetryEvent>,
    context_info: VecDeque<TelemetryContextInfo>,
    logs: VecDeque<TelemetryLogEntry>,
    network_estimator: NetworkEstimator,
    dc_estimators: BTreeMap<i32, NetworkEstimator>,
    account_estimators: BTreeMap<usize, NetworkEstimator>,
}

pub struct TelemetryStore {
    started_at: Instant,
    chunks_served: AtomicU64,
    bytes_delivered: AtomicU64,
    total_latency_ms: AtomicU64,
    last_latency_ms: AtomicU64,
    timeouts: AtomicU64,
    retries: AtomicU64,
    errors: AtomicU64,
    runner_drops: AtomicU64,
    runner_recoveries: AtomicU64,
    dc_disconnects: AtomicU64,
    flood_waits: AtomicU64,
    last_flood_wait_secs: AtomicI64,
    ram_cache_hits: AtomicU64,
    disk_cache_hits: AtomicU64,
    singleflight_hits: AtomicU64,
    cache_misses: AtomicU64,
    active_streams: Arc<AtomicUsize>,
    next_stream_id: AtomicU64,
    active_stream_entries: Arc<Mutex<Vec<(u64, ActiveStreamInfo)>>>,
    inner: Mutex<MutableTelemetry>,
}

impl Default for TelemetryStore {
    fn default() -> Self {
        Self::new()
    }
}

fn now_unix_ms() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis() as u64)
        .unwrap_or(0)
}

fn is_token_char(b: u8) -> bool {
    b.is_ascii_alphanumeric() || b == b'_' || b == b'-'
}

fn is_url_stop(b: u8) -> bool {
    b.is_ascii_whitespace() || matches!(b, b'"' | b'\'' | b'<' | b'>' | b')' | b']' | b'}' | b',')
}

fn is_path_stop(b: u8) -> bool {
    b.is_ascii_whitespace()
        || matches!(
            b,
            b'"' | b'\'' | b'<' | b'>' | b')' | b']' | b'}' | b',' | b';'
        )
}

fn is_email_local_char(b: u8) -> bool {
    b.is_ascii_alphanumeric() || matches!(b, b'.' | b'_' | b'%' | b'+' | b'-')
}

fn is_email_domain_char(b: u8) -> bool {
    b.is_ascii_alphanumeric() || b == b'.' || b == b'-'
}

fn redact_bearer_tokens(input: &str) -> String {
    let bytes = input.as_bytes();
    let mut out = String::with_capacity(input.len());
    let mut i = 0;
    while i < bytes.len() {
        if i + 7 <= bytes.len()
            && bytes[i..i + 7].eq_ignore_ascii_case(b"bearer ")
            && (i == 0 || !bytes[i - 1].is_ascii_alphanumeric())
        {
            let mut j = i + 7;
            while j < bytes.len() && bytes[j] == b' ' {
                j += 1;
            }
            let tok_start = j;
            while j < bytes.len()
                && !bytes[j].is_ascii_whitespace()
                && !matches!(bytes[j], b'"' | b'\'' | b',' | b';' | b')' | b']')
            {
                j += 1;
            }
            if j > tok_start {
                out.push_str(&input[i..tok_start]);
                out.push_str("[REDACTED]");
                i = j;
                continue;
            }
        }
        let ch = input[i..].chars().next().unwrap();
        out.push(ch);
        i += ch.len_utf8();
    }
    out
}

fn redact_jwt_tokens(input: &str) -> String {
    let bytes = input.as_bytes();
    let mut out = String::with_capacity(input.len());
    let mut i = 0;
    while i < bytes.len() {
        if i + 3 < bytes.len()
            && &bytes[i..i + 3] == b"eyJ"
            && (i == 0 || !is_token_char(bytes[i - 1]))
        {
            let mut j = i;
            while j < bytes.len() && (is_token_char(bytes[j]) || bytes[j] == b'.') {
                j += 1;
            }
            let candidate = &input[i..j];
            let mut parts = candidate.split('.');
            let p1 = parts.next().unwrap_or("");
            let p2 = parts.next().unwrap_or("");
            let p3 = parts.next().unwrap_or("");
            if p1.len() >= 8 && p2.len() >= 8 && p3.len() >= 8 && parts.next().is_none() {
                out.push_str("[REDACTED_JWT]");
                i = j;
                continue;
            }
        }
        let ch = input[i..].chars().next().unwrap();
        out.push(ch);
        i += ch.len_utf8();
    }
    out
}

fn redact_bot_tokens(input: &str) -> String {
    let bytes = input.as_bytes();
    let mut out = String::with_capacity(input.len());
    let mut i = 0;
    while i < bytes.len() {
        if bytes[i].is_ascii_digit() && (i == 0 || !bytes[i - 1].is_ascii_digit()) {
            let mut d = i;
            while d < bytes.len() && bytes[d].is_ascii_digit() {
                d += 1;
            }
            let digit_len = d - i;
            if (7..=12).contains(&digit_len) && d < bytes.len() && bytes[d] == b':' {
                let mut t = d + 1;
                while t < bytes.len() && is_token_char(bytes[t]) {
                    t += 1;
                }
                if t - (d + 1) >= 30 {
                    out.push_str("[REDACTED_BOT_TOKEN]");
                    i = t;
                    continue;
                }
            }
        }
        let ch = input[i..].chars().next().unwrap();
        out.push(ch);
        i += ch.len_utf8();
    }
    out
}

fn redact_url_queries(input: &str) -> String {
    let bytes = input.as_bytes();
    let mut out = String::with_capacity(input.len());
    let mut i = 0;
    while i < bytes.len() {
        let is_https = i + 8 <= bytes.len() && bytes[i..i + 8].eq_ignore_ascii_case(b"https://");
        let is_http = i + 7 <= bytes.len() && bytes[i..i + 7].eq_ignore_ascii_case(b"http://");
        if is_https || is_http {
            let mut j = i + if is_https { 8 } else { 7 };
            let mut query_pos = None;
            while j < bytes.len() && !is_url_stop(bytes[j]) {
                if bytes[j] == b'?' && query_pos.is_none() {
                    query_pos = Some(j);
                }
                j += 1;
            }
            if let Some(q) = query_pos {
                out.push_str(&input[i..q + 1]);
                out.push_str("[REDACTED]");
                i = j;
                continue;
            }
        }
        let ch = input[i..].chars().next().unwrap();
        out.push(ch);
        i += ch.len_utf8();
    }
    out
}

fn redact_emails(input: &str) -> String {
    let bytes = input.as_bytes();
    let mut out = String::with_capacity(input.len());
    let mut i = 0;
    while i < bytes.len() {
        if is_email_local_char(bytes[i]) {
            let start = i;
            let mut j = i;
            while j < bytes.len() && is_email_local_char(bytes[j]) {
                j += 1;
            }
            if j > start && j < bytes.len() && bytes[j] == b'@' {
                let d_start = j + 1;
                let mut k = d_start;
                while k < bytes.len() && is_email_domain_char(bytes[k]) {
                    k += 1;
                }
                while k > d_start && bytes[k - 1] == b'.' {
                    k -= 1;
                }
                let domain = &input[d_start..k];
                let has_valid_tld = domain
                    .rsplit_once('.')
                    .map(|(host, tld)| {
                        !host.is_empty()
                            && tld.len() >= 2
                            && tld.bytes().all(|b| b.is_ascii_alphabetic())
                    })
                    .unwrap_or(false);
                if has_valid_tld {
                    out.push_str("[REDACTED_EMAIL]");
                    i = k;
                    continue;
                }
            }
        }
        let ch = input[i..].chars().next().unwrap();
        out.push(ch);
        i += ch.len_utf8();
    }
    out
}

fn redact_phone_numbers(input: &str) -> String {
    let bytes = input.as_bytes();
    let mut out = String::with_capacity(input.len());
    let mut i = 0;
    while i < bytes.len() {
        if bytes[i] == b'+'
            && i + 1 < bytes.len()
            && bytes[i + 1].is_ascii_digit()
            && (i == 0 || !bytes[i - 1].is_ascii_alphanumeric())
        {
            let mut j = i + 1;
            let mut digits = 0usize;
            let mut last_digit_end = j;
            while j < bytes.len() {
                let b = bytes[j];
                if b.is_ascii_digit() {
                    digits += 1;
                    last_digit_end = j + 1;
                    j += 1;
                } else if matches!(b, b' ' | b'-' | b'(' | b')' | b'.') {
                    j += 1;
                } else {
                    break;
                }
            }
            if (8..=16).contains(&digits) {
                out.push_str("[REDACTED_PHONE]");
                i = last_digit_end;
                continue;
            }
        }
        let ch = input[i..].chars().next().unwrap();
        out.push(ch);
        i += ch.len_utf8();
    }
    out
}

fn redact_absolute_paths(input: &str) -> String {
    const UNIX_PREFIXES: &[&str] = &[
        "/home/",
        "/Users/",
        "/root/",
        "/data/",
        "/storage/",
        "/var/",
        "/tmp/",
        "/etc/",
        "/opt/",
        "/mnt/",
        "/media/",
        "/sdcard/",
    ];
    let bytes = input.as_bytes();
    let mut out = String::with_capacity(input.len());
    let mut i = 0;
    while i < bytes.len() {
        let prev_ok = i == 0
            || (!bytes[i - 1].is_ascii_alphanumeric()
                && bytes[i - 1] != b':'
                && bytes[i - 1] != b'/');
        if prev_ok && bytes[i] == b'/' {
            let rest = &input[i..];
            if UNIX_PREFIXES.iter().any(|p| rest.starts_with(p)) {
                let mut j = i;
                while j < bytes.len() && !is_path_stop(bytes[j]) {
                    j += 1;
                }
                out.push_str("[REDACTED_PATH]");
                i = j;
                continue;
            }
        }
        if prev_ok
            && i + 3 <= bytes.len()
            && bytes[i].is_ascii_alphabetic()
            && bytes[i + 1] == b':'
            && (bytes[i + 2] == b'\\' || bytes[i + 2] == b'/')
        {
            let mut j = i + 3;
            while j < bytes.len() && !is_path_stop(bytes[j]) {
                j += 1;
            }
            out.push_str("[REDACTED_PATH]");
            i = j;
            continue;
        }
        let ch = input[i..].chars().next().unwrap();
        out.push(ch);
        i += ch.len_utf8();
    }
    out
}

fn redact_contextual_ids_and_secrets(input: &str) -> String {
    const ID_KEYS: &[&str] = &[
        "chat_id",
        "chatid",
        "user_id",
        "userid",
        "peer_id",
        "peerid",
        "from_id",
        "sender_id",
        "account_id",
        "owner_id",
        "channel_id",
        "tg_id",
        "chat",
        "user",
        "peer",
    ];
    const SECRET_KEYS: &[&str] = &[
        "api_hash",
        "api_key",
        "session_string",
        "password",
        "secret",
        "access_token",
        "refresh_token",
        "bot_token",
        "token",
        "phone_number",
        "phone",
    ];

    let bytes = input.as_bytes();
    let mut out = String::with_capacity(input.len());
    let mut i = 0;
    while i < bytes.len() {
        let prev_ok = i == 0 || (!bytes[i - 1].is_ascii_alphanumeric() && bytes[i - 1] != b'_');

        if prev_ok
            && i + 4 < bytes.len()
            && &bytes[i..i + 4] == b"-100"
            && bytes[i + 4].is_ascii_digit()
        {
            let mut j = i + 4;
            while j < bytes.len() && bytes[j].is_ascii_digit() {
                j += 1;
            }
            if j - (i + 4) >= 7 {
                out.push_str("[REDACTED_ID]");
                i = j;
                continue;
            }
        }

        if prev_ok && bytes[i].is_ascii_alphabetic() {
            let rest = &input[i..];

            if let Some(key) = ID_KEYS.iter().find(|k| {
                rest.len() > k.len()
                    && rest.as_bytes()[..k.len()].eq_ignore_ascii_case(k.as_bytes())
                    && !rest.as_bytes()[k.len()].is_ascii_alphanumeric()
                    && rest.as_bytes()[k.len()] != b'_'
            }) {
                let mut j = i + key.len();
                if j < bytes.len() && matches!(bytes[j], b'"' | b'\'') {
                    j += 1;
                }
                while j < bytes.len() && bytes[j].is_ascii_whitespace() {
                    j += 1;
                }
                if j < bytes.len() && matches!(bytes[j], b'=' | b':') {
                    j += 1;
                    while j < bytes.len() && bytes[j].is_ascii_whitespace() {
                        j += 1;
                    }
                    let val_start = j;
                    let quoted = j < bytes.len() && matches!(bytes[j], b'"' | b'\'');
                    if quoted {
                        j += 1;
                    }
                    let num_start = j;
                    if j < bytes.len() && bytes[j] == b'-' {
                        j += 1;
                    }
                    let d_start = j;
                    while j < bytes.len() && bytes[j].is_ascii_digit() {
                        j += 1;
                    }
                    let digits = j - d_start;
                    if digits >= 5 {
                        if quoted && j < bytes.len() && bytes[j] == bytes[val_start] {
                            j += 1;
                        }
                        out.push_str(&input[i..num_start]);
                        out.push_str("[REDACTED_ID]");
                        if quoted && j > num_start && bytes[j - 1] == bytes[val_start] {
                            out.push(bytes[val_start] as char);
                        }
                        i = j;
                        continue;
                    }
                } else {
                    let num_start = j;
                    if j < bytes.len() && bytes[j] == b'-' {
                        j += 1;
                    }
                    let d_start = j;
                    while j < bytes.len() && bytes[j].is_ascii_digit() {
                        j += 1;
                    }
                    if j - d_start >= 6 {
                        out.push_str(&input[i..num_start]);
                        out.push_str("[REDACTED_ID]");
                        i = j;
                        continue;
                    }
                }
            }

            if let Some(key) = SECRET_KEYS.iter().find(|k| {
                rest.len() > k.len()
                    && rest.as_bytes()[..k.len()].eq_ignore_ascii_case(k.as_bytes())
                    && !rest.as_bytes()[k.len()].is_ascii_alphanumeric()
                    && rest.as_bytes()[k.len()] != b'_'
            }) {
                let mut j = i + key.len();
                if j < bytes.len() && matches!(bytes[j], b'"' | b'\'') {
                    j += 1;
                }
                while j < bytes.len() && bytes[j].is_ascii_whitespace() {
                    j += 1;
                }
                if j < bytes.len() && matches!(bytes[j], b'=' | b':') {
                    j += 1;
                    while j < bytes.len() && bytes[j].is_ascii_whitespace() {
                        j += 1;
                    }
                    let val_start = j;
                    let quoted = j < bytes.len() && matches!(bytes[j], b'"' | b'\'');
                    if quoted {
                        j += 1;
                        let inner_start = j;
                        while j < bytes.len() && bytes[j] != bytes[val_start] {
                            j += 1;
                        }
                        if j > inner_start && &input[inner_start..j] != "[REDACTED]" {
                            out.push_str(&input[i..inner_start]);
                            out.push_str("[REDACTED]");
                            if j < bytes.len() {
                                out.push(bytes[j] as char);
                                j += 1;
                            }
                            i = j;
                            continue;
                        }
                    } else {
                        while j < bytes.len()
                            && !bytes[j].is_ascii_whitespace()
                            && !matches!(bytes[j], b',' | b';' | b')' | b']' | b'}' | b'&')
                        {
                            j += 1;
                        }
                        if j > val_start && !input[val_start..j].starts_with("[REDACTED") {
                            out.push_str(&input[i..val_start]);
                            out.push_str("[REDACTED]");
                            i = j;
                            continue;
                        }
                    }
                }
            }
        }

        let ch = input[i..].chars().next().unwrap();
        out.push(ch);
        i += ch.len_utf8();
    }
    out
}

/// Strictly redacts tokens, JWTs, Telegram bot tokens, URL query strings,
/// emails, phone numbers, absolute file paths, and chat/user numeric IDs.
pub fn scrub_text(raw: &str) -> String {
    let s = redact_bearer_tokens(raw);
    let s = redact_jwt_tokens(&s);
    let s = redact_url_queries(&s);
    let s = redact_bot_tokens(&s);
    let s = redact_emails(&s);
    let s = redact_phone_numbers(&s);
    let s = redact_absolute_paths(&s);
    redact_contextual_ids_and_secrets(&s)
}

fn truncate_clean(raw: &str, max_len: usize, preserve_newlines: bool) -> String {
    let scrubbed = scrub_text(raw);
    let cleaned: String = scrubbed
        .chars()
        .map(|c| {
            if c.is_control() && !(preserve_newlines && c == '\n') {
                ' '
            } else {
                c
            }
        })
        .collect();
    let trimmed = cleaned.trim();
    if trimmed.len() <= max_len {
        trimmed.to_string()
    } else {
        let mut end = max_len;
        while !trimmed.is_char_boundary(end) && end > 0 {
            end -= 1;
        }
        format!("{}...", &trimmed[..end])
    }
}

fn scrub_meta(meta: BTreeMap<String, serde_json::Value>) -> BTreeMap<String, serde_json::Value> {
    let mut clean = BTreeMap::new();
    for (k, v) in meta {
        let kl = k.to_ascii_lowercase();
        if BLOCKED_META_KEYS
            .iter()
            .any(|blocked| kl == *blocked || kl.contains(blocked))
        {
            continue;
        }
        let scrubbed_v = match v {
            serde_json::Value::String(s) => {
                serde_json::Value::String(truncate_clean(&s, 160, false))
            }
            other => other,
        };
        clean.insert(k, scrubbed_v);
    }
    clean
}

fn normalize_log_level(level: &str) -> &'static str {
    match level.trim().to_ascii_lowercase().as_str() {
        "warn" | "warning" => "warn",
        "crash" | "fatal" | "panic" => "crash",
        _ => "error",
    }
}

/// Keeps recent error strings short, redacted, and free of control chars/newlines.
fn sanitize_error_message(raw: &str) -> String {
    truncate_clean(raw, MAX_ERROR_MSG_LEN, false)
}

impl TelemetryStore {
    pub fn new() -> Self {
        Self {
            started_at: Instant::now(),
            chunks_served: AtomicU64::new(0),
            bytes_delivered: AtomicU64::new(0),
            total_latency_ms: AtomicU64::new(0),
            last_latency_ms: AtomicU64::new(0),
            timeouts: AtomicU64::new(0),
            retries: AtomicU64::new(0),
            errors: AtomicU64::new(0),
            runner_drops: AtomicU64::new(0),
            runner_recoveries: AtomicU64::new(0),
            dc_disconnects: AtomicU64::new(0),
            flood_waits: AtomicU64::new(0),
            last_flood_wait_secs: AtomicI64::new(0),
            ram_cache_hits: AtomicU64::new(0),
            disk_cache_hits: AtomicU64::new(0),
            singleflight_hits: AtomicU64::new(0),
            cache_misses: AtomicU64::new(0),
            active_streams: Arc::new(AtomicUsize::new(0)),
            next_stream_id: AtomicU64::new(1),
            active_stream_entries: Arc::new(Mutex::new(Vec::new())),
            inner: Mutex::new(MutableTelemetry::default()),
        }
    }

    pub fn track_active_stream(&self) -> ActiveStreamGuard {
        self.active_streams.fetch_add(1, Ordering::Relaxed);
        ActiveStreamGuard {
            active_streams: Arc::clone(&self.active_streams),
            entry_id: None,
            active_stream_entries: Arc::clone(&self.active_stream_entries),
        }
    }

    pub fn track_active_stream_entry(&self, chat_id: i64, message_id: i32) -> ActiveStreamGuard {
        let id = self.next_stream_id.fetch_add(1, Ordering::Relaxed);
        self.active_streams.fetch_add(1, Ordering::Relaxed);
        {
            let mut guard = self
                .active_stream_entries
                .lock()
                .unwrap_or_else(|e| e.into_inner());
            guard.push((
                id,
                ActiveStreamInfo {
                    chat_id: chat_id.to_string(),
                    message_id,
                },
            ));
        }
        ActiveStreamGuard {
            active_streams: Arc::clone(&self.active_streams),
            entry_id: Some(id),
            active_stream_entries: Arc::clone(&self.active_stream_entries),
        }
    }

    /// Returns deduplicated currently-active streaming `(chat_id, message_id)` entries.
    pub fn active_streams_list(&self) -> Vec<ActiveStreamInfo> {
        let guard = self
            .active_stream_entries
            .lock()
            .unwrap_or_else(|e| e.into_inner());
        let mut out = Vec::with_capacity(guard.len());
        for (_, info) in guard.iter() {
            if !out.contains(info) {
                out.push(info.clone());
            }
        }
        out
    }

    pub fn record_ram_hit(&self) {
        self.ram_cache_hits.fetch_add(1, Ordering::Relaxed);
    }

    pub fn record_disk_hit(&self) {
        self.disk_cache_hits.fetch_add(1, Ordering::Relaxed);
    }

    pub fn record_singleflight_hit(&self) {
        self.singleflight_hits.fetch_add(1, Ordering::Relaxed);
    }

    pub fn record_cache_miss(&self) {
        self.cache_misses.fetch_add(1, Ordering::Relaxed);
    }

    pub fn record_chunk_success(&self, dc_id: i32, bytes: usize, latency_ms: u64) {
        self.record_chunk_success_for_slot(None, dc_id, bytes, latency_ms, None);
    }

    /// Records a completed Telegram network fetch (never cache hits!) with
    /// optional account `slot` isolation and separated `queue_wait_ms`.
    pub fn record_chunk_success_for_slot(
        &self,
        slot: Option<usize>,
        dc_id: i32,
        bytes: usize,
        network_latency_ms: u64,
        queue_wait_ms: Option<u64>,
    ) {
        let bytes_u64 = bytes as u64;
        self.chunks_served.fetch_add(1, Ordering::Relaxed);
        self.bytes_delivered.fetch_add(bytes_u64, Ordering::Relaxed);
        self.total_latency_ms
            .fetch_add(network_latency_ms, Ordering::Relaxed);
        self.last_latency_ms
            .store(network_latency_ms, Ordering::Relaxed);

        let now = Instant::now();
        let mut inner = self.inner.lock().unwrap_or_else(|e| e.into_inner());
        let entry = inner.per_dc.entry(dc_id).or_insert_with(|| DcTelemetry {
            dc_id,
            ..DcTelemetry::default()
        });
        entry.chunks_served += 1;
        entry.bytes_delivered += bytes_u64;
        entry.total_latency_ms += network_latency_ms;
        entry.last_latency_ms = network_latency_ms;
        entry.recompute_avg();

        inner
            .network_estimator
            .record_network_success_at(bytes, network_latency_ms, now);
        if let Some(wait) = queue_wait_ms {
            inner.network_estimator.record_queue_wait(wait);
        }

        if inner.dc_estimators.contains_key(&dc_id) || inner.dc_estimators.len() < MAX_DC_ESTIMATORS
        {
            let est = inner.dc_estimators.entry(dc_id).or_default();
            est.record_network_success_at(bytes, network_latency_ms, now);
            if let Some(wait) = queue_wait_ms {
                est.record_queue_wait(wait);
            }
        }

        if let Some(s) = slot {
            if inner.account_estimators.contains_key(&s)
                || inner.account_estimators.len() < MAX_ACCOUNT_ESTIMATORS
            {
                let est = inner.account_estimators.entry(s).or_default();
                est.record_network_success_at(bytes, network_latency_ms, now);
                if let Some(wait) = queue_wait_ms {
                    est.record_queue_wait(wait);
                }
            }
        }
    }

    pub fn record_request_failure(&self, slot: Option<usize>, dc_id: i32) {
        let now = Instant::now();
        let mut inner = self.inner.lock().unwrap_or_else(|e| e.into_inner());
        inner.network_estimator.record_failure_at(now);
        if inner.dc_estimators.contains_key(&dc_id) || inner.dc_estimators.len() < MAX_DC_ESTIMATORS
        {
            inner
                .dc_estimators
                .entry(dc_id)
                .or_default()
                .record_failure_at(now);
        }
        if let Some(s) = slot {
            if inner.account_estimators.contains_key(&s)
                || inner.account_estimators.len() < MAX_ACCOUNT_ESTIMATORS
            {
                inner
                    .account_estimators
                    .entry(s)
                    .or_default()
                    .record_failure_at(now);
            }
        }
    }

    pub fn network_snapshot(&self) -> NetworkEstimatorSnapshot {
        let inner = self.inner.lock().unwrap_or_else(|e| e.into_inner());
        NetworkEstimatorSnapshot {
            global: inner.network_estimator.snapshot(),
            per_dc: inner
                .dc_estimators
                .iter()
                .map(|(k, v)| (*k, v.snapshot()))
                .collect(),
            per_account: inner
                .account_estimators
                .iter()
                .map(|(k, v)| (*k, v.snapshot()))
                .collect(),
        }
    }

    pub fn record_retry(&self, dc_id: i32) {
        self.retries.fetch_add(1, Ordering::Relaxed);
        let mut inner = self.inner.lock().unwrap_or_else(|e| e.into_inner());
        let entry = inner.per_dc.entry(dc_id).or_insert_with(|| DcTelemetry {
            dc_id,
            ..DcTelemetry::default()
        });
        entry.retries += 1;
    }

    pub fn record_timeout(&self, dc_id: i32, message: &str) {
        self.timeouts.fetch_add(1, Ordering::Relaxed);
        let mut inner = self.inner.lock().unwrap_or_else(|e| e.into_inner());
        let entry = inner.per_dc.entry(dc_id).or_insert_with(|| DcTelemetry {
            dc_id,
            ..DcTelemetry::default()
        });
        entry.timeouts += 1;
        inner.network_estimator.record_failure();
        if let Some(est) = inner.dc_estimators.get_mut(&dc_id) {
            est.record_failure();
        }
        Self::push_event(&mut inner.recent_errors, dc_id, "timeout", message);
    }

    pub fn record_dc_disconnect(&self, dc_id: i32) {
        self.dc_disconnects.fetch_add(1, Ordering::Relaxed);
        let mut inner = self.inner.lock().unwrap_or_else(|e| e.into_inner());
        let entry = inner.per_dc.entry(dc_id).or_insert_with(|| DcTelemetry {
            dc_id,
            ..DcTelemetry::default()
        });
        entry.dc_disconnects += 1;
    }

    pub fn record_runner_drop(&self, dc_id: i32, message: &str) {
        self.runner_drops.fetch_add(1, Ordering::Relaxed);
        let mut inner = self.inner.lock().unwrap_or_else(|e| e.into_inner());
        let entry = inner.per_dc.entry(dc_id).or_insert_with(|| DcTelemetry {
            dc_id,
            ..DcTelemetry::default()
        });
        entry.runner_drops += 1;
        Self::push_event(&mut inner.recent_errors, dc_id, "runner_dropped", message);
    }

    pub fn record_runner_recovery(&self, dc_id: i32, message: &str) {
        self.runner_recoveries.fetch_add(1, Ordering::Relaxed);
        let mut inner = self.inner.lock().unwrap_or_else(|e| e.into_inner());
        let entry = inner.per_dc.entry(dc_id).or_insert_with(|| DcTelemetry {
            dc_id,
            ..DcTelemetry::default()
        });
        entry.runner_recoveries += 1;
        Self::push_event(&mut inner.recent_errors, dc_id, "runner_recovery", message);
    }

    pub fn record_flood_wait(&self, dc_id: i32, wait_secs: u64) {
        self.flood_waits.fetch_add(1, Ordering::Relaxed);
        self.last_flood_wait_secs
            .store(wait_secs.min(i64::MAX as u64) as i64, Ordering::Relaxed);
        let mut inner = self.inner.lock().unwrap_or_else(|e| e.into_inner());
        let entry = inner.per_dc.entry(dc_id).or_insert_with(|| DcTelemetry {
            dc_id,
            ..DcTelemetry::default()
        });
        entry.flood_waits += 1;
        entry.last_flood_wait_secs = wait_secs;
        inner.network_estimator.record_failure();
        if inner.dc_estimators.contains_key(&dc_id) || inner.dc_estimators.len() < MAX_DC_ESTIMATORS
        {
            inner
                .dc_estimators
                .entry(dc_id)
                .or_default()
                .record_failure();
        }
        Self::push_event(
            &mut inner.recent_errors,
            dc_id,
            "flood_wait",
            &format!("FLOOD_WAIT_{wait_secs}"),
        );
    }

    pub fn record_error(&self, dc_id: i32, kind: &str, message: &str) {
        self.errors.fetch_add(1, Ordering::Relaxed);
        let mut inner = self.inner.lock().unwrap_or_else(|e| e.into_inner());
        let entry = inner.per_dc.entry(dc_id).or_insert_with(|| DcTelemetry {
            dc_id,
            ..DcTelemetry::default()
        });
        entry.errors += 1;
        inner.network_estimator.record_failure();
        if inner.dc_estimators.contains_key(&dc_id) || inner.dc_estimators.len() < MAX_DC_ESTIMATORS
        {
            inner
                .dc_estimators
                .entry(dc_id)
                .or_default()
                .record_failure();
        }
        Self::push_event(&mut inner.recent_errors, dc_id, kind, message);
    }

    fn push_event(buf: &mut VecDeque<TelemetryEvent>, dc_id: i32, kind: &str, message: &str) {
        while buf.len() >= MAX_RECENT_ERRORS {
            buf.pop_front();
        }
        buf.push_back(TelemetryEvent {
            ts_ms: now_unix_ms(),
            dc_id,
            kind: kind.to_string(),
            message: sanitize_error_message(message),
        });
    }

    pub fn record_info(&self, component: &str, message: &str) {
        let mut inner = self.inner.lock().unwrap_or_else(|e| e.into_inner());
        while inner.context_info.len() >= MAX_CONTEXT_INFO_LOGS {
            inner.context_info.pop_front();
        }
        inner.context_info.push_back(TelemetryContextInfo {
            ts_ms: now_unix_ms(),
            component: truncate_clean(component, 64, false),
            message: truncate_clean(message, MAX_LOG_MSG_LEN, false),
        });
    }

    pub fn record_log(
        &self,
        level: &str,
        component: &str,
        error_code: Option<&str>,
        message: &str,
        stack: Option<&str>,
        meta: Option<BTreeMap<String, serde_json::Value>>,
    ) {
        let mut inner = self.inner.lock().unwrap_or_else(|e| e.into_inner());
        while inner.logs.len() >= MAX_ERROR_LOGS {
            inner.logs.pop_front();
        }
        let clean_meta = meta.map(scrub_meta).filter(|m| !m.is_empty());
        inner.logs.push_back(TelemetryLogEntry {
            ts_ms: now_unix_ms(),
            level: normalize_log_level(level).to_string(),
            component: truncate_clean(component, 64, false),
            error_code: error_code
                .map(|c| truncate_clean(c, 64, false))
                .filter(|c| !c.is_empty()),
            message: truncate_clean(message, MAX_LOG_MSG_LEN, false),
            stack: stack
                .map(|s| truncate_clean(s, MAX_STACK_LEN, true))
                .filter(|s| !s.is_empty()),
            meta: clean_meta,
        });
    }

    pub fn record_warn(
        &self,
        component: &str,
        error_code: Option<&str>,
        message: &str,
        meta: Option<BTreeMap<String, serde_json::Value>>,
    ) {
        self.record_log("warn", component, error_code, message, None, meta);
    }

    pub fn record_crash(
        &self,
        component: &str,
        error_code: Option<&str>,
        message: &str,
        stack: Option<&str>,
        meta: Option<BTreeMap<String, serde_json::Value>>,
    ) {
        self.record_log("crash", component, error_code, message, stack, meta);
    }

    pub fn logs_snapshot(&self, install_id: &str, app_version: &str) -> TelemetryLogsSnapshot {
        let inner = self.inner.lock().unwrap_or_else(|e| e.into_inner());
        TelemetryLogsSnapshot {
            install_id: install_id.to_string(),
            platform: "rust",
            app_version: app_version.to_string(),
            logs: inner.logs.iter().cloned().collect(),
            context_info: inner.context_info.iter().cloned().collect(),
        }
    }

    pub fn drain_logs_snapshot(
        &self,
        install_id: &str,
        app_version: &str,
    ) -> TelemetryLogsSnapshot {
        let mut inner = self.inner.lock().unwrap_or_else(|e| e.into_inner());
        TelemetryLogsSnapshot {
            install_id: install_id.to_string(),
            platform: "rust",
            app_version: app_version.to_string(),
            logs: inner.logs.drain(..).collect(),
            context_info: inner.context_info.iter().cloned().collect(),
        }
    }

    pub fn snapshot(&self) -> TelemetryMetrics {
        let chunks = self.chunks_served.load(Ordering::Relaxed);
        let bytes = self.bytes_delivered.load(Ordering::Relaxed);
        let total_lat = self.total_latency_ms.load(Ordering::Relaxed);
        let avg_latency_ms = if chunks > 0 {
            ((total_lat as f64) / (chunks as f64) * 10.0).round() / 10.0
        } else {
            0.0
        };
        let bytes_delivered_mb = ((bytes as f64) / (1024.0 * 1024.0) * 100.0).round() / 100.0;

        let ram_cache_hits = self.ram_cache_hits.load(Ordering::Relaxed);
        let disk_cache_hits = self.disk_cache_hits.load(Ordering::Relaxed);
        let singleflight_hits = self.singleflight_hits.load(Ordering::Relaxed);
        let cache_misses = self.cache_misses.load(Ordering::Relaxed);
        let total_lookups = ram_cache_hits
            .saturating_add(disk_cache_hits)
            .saturating_add(cache_misses);
        let cache_hit_ratio = if total_lookups > 0 {
            (((ram_cache_hits.saturating_add(disk_cache_hits)) as f64) / (total_lookups as f64)
                * 1000.0)
                .round()
                / 1000.0
        } else {
            0.0
        };

        let inner = self.inner.lock().unwrap_or_else(|e| e.into_inner());
        TelemetryMetrics {
            uptime_secs: self.started_at.elapsed().as_secs(),
            chunks_served: chunks,
            bytes_delivered: bytes,
            bytes_delivered_mb,
            avg_latency_ms,
            last_latency_ms: self.last_latency_ms.load(Ordering::Relaxed),
            timeouts: self.timeouts.load(Ordering::Relaxed),
            retries: self.retries.load(Ordering::Relaxed),
            errors: self.errors.load(Ordering::Relaxed),
            runner_drops: self.runner_drops.load(Ordering::Relaxed),
            runner_recoveries: self.runner_recoveries.load(Ordering::Relaxed),
            dc_disconnects: self.dc_disconnects.load(Ordering::Relaxed),
            flood_waits: self.flood_waits.load(Ordering::Relaxed),
            last_flood_wait_secs: self.last_flood_wait_secs.load(Ordering::Relaxed).max(0) as u64,
            ram_cache_hits,
            disk_cache_hits,
            singleflight_hits,
            cache_misses,
            cache_hit_ratio,
            active_streams: self.active_streams.load(Ordering::Relaxed),
            per_dc: inner.per_dc.values().cloned().collect(),
            recent_errors: inner.recent_errors.iter().cloned().collect(),
            network: NetworkEstimatorSnapshot {
                global: inner.network_estimator.snapshot(),
                per_dc: inner
                    .dc_estimators
                    .iter()
                    .map(|(k, v)| (*k, v.snapshot()))
                    .collect(),
                per_account: inner
                    .account_estimators
                    .iter()
                    .map(|(k, v)| (*k, v.snapshot()))
                    .collect(),
            },
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_telemetry_counters_per_dc_and_ring_buffer() {
        let store = TelemetryStore::new();
        {
            let _g = store.track_active_stream();
            assert_eq!(store.snapshot().active_streams, 1);
            store.record_ram_hit();
            store.record_disk_hit();
            store.record_singleflight_hit();
            store.record_cache_miss();
            store.record_chunk_success(1, 524_288, 2_000);
            store.record_chunk_success(4, 524_288, 400);
            store.record_timeout(1, "GetFile timeout on slot 0");
            store.record_dc_disconnect(1);
            store.record_flood_wait(1, 12);
            store.record_runner_drop(1, "SenderPoolRunner was dropped during retry at send");
            store.record_runner_recovery(1, "slot=0 express=true lanes=1");
            store.record_retry(1);
        }
        for i in 0..25 {
            store.record_error(1, "rpc", &format!("err-{i}\nline2"));
        }

        let snap = store.snapshot();
        assert_eq!(snap.active_streams, 0);
        assert!(store.active_streams_list().is_empty());
        assert_eq!(snap.chunks_served, 2);
        assert_eq!(snap.bytes_delivered, 1_048_576);
        assert_eq!(snap.avg_latency_ms, 1200.0);
        assert_eq!(snap.last_latency_ms, 400);
        assert_eq!(snap.ram_cache_hits, 1);
        assert_eq!(snap.disk_cache_hits, 1);
        assert_eq!(snap.singleflight_hits, 1);
        assert_eq!(snap.cache_misses, 1);
        assert!((snap.cache_hit_ratio - 0.667).abs() < 1e-6);
        assert_eq!(snap.timeouts, 1);
        assert_eq!(snap.dc_disconnects, 1);
        assert_eq!(snap.flood_waits, 1);
        assert_eq!(snap.last_flood_wait_secs, 12);
        assert_eq!(snap.runner_drops, 1);
        assert_eq!(snap.runner_recoveries, 1);
        assert_eq!(snap.retries, 1);
        assert_eq!(snap.errors, 25);
        assert_eq!(snap.per_dc.len(), 2);
        assert_eq!(snap.per_dc[0].dc_id, 1);
        assert_eq!(snap.per_dc[0].runner_drops, 1);
        assert_eq!(snap.per_dc[0].runner_recoveries, 1);
        assert_eq!(snap.per_dc[0].avg_latency_ms, 2000.0);
        assert_eq!(snap.per_dc[1].dc_id, 4);
        assert_eq!(snap.per_dc[1].runner_drops, 0);
        assert_eq!(snap.per_dc[1].runner_recoveries, 0);
        assert_eq!(snap.per_dc[1].avg_latency_ms, 400.0);
        assert_eq!(snap.recent_errors.len(), MAX_RECENT_ERRORS);
        assert!(!snap.recent_errors.last().unwrap().message.contains('\n'));
    }

    #[test]
    fn test_scrub_text_redacts_secrets_and_pii() {
        let raw = concat!(
            "auth Bearer secretToken123.xyz ",
            "jwt=", "eyJhbGciOiJIUzI1NiJ9", ".", "eyJzdWIiOiIxMjM0NTY3ODkwIn0", ".", "dozjgNryP4J3jVmNHl0w ",
            "bot https://api.telegram.org/bot1234567890:AAHdqTcvCH1vGWJxfSeofSAs0K5PALDsaw/getMe?timeout=30 ",
            "mail alice.dev+tag@example.org ",
            "call +1 (555) 234-5678 ",
            "unix /home/nandha/app/session.dat ",
            "android /data/user/0/com.tgpowersuite.app/files/tg.session ",
            "win C:\\Users\\Alice\\tg\\config.json ",
            "chat_id=-1001234567890 ",
            "\"user_id\": 987654321 ",
            "url=https://stream.example.com/v1/file?token=abc&sig=999"
        );
        let scrubbed = scrub_text(raw);

        assert!(!scrubbed.contains("secretToken123"));
        assert!(!scrubbed.contains("eyJhbGciOiJIUzI1NiJ9"));
        assert!(!scrubbed.contains("1234567890:AAHdqTcvCH1vGWJxfSeofSAs0K5PALDsaw"));
        assert!(!scrubbed.contains("timeout=30"));
        assert!(!scrubbed.contains("alice.dev+tag@example.org"));
        assert!(!scrubbed.contains("555) 234-5678"));
        assert!(!scrubbed.contains("/home/nandha"));
        assert!(!scrubbed.contains("/data/user/0"));
        assert!(!scrubbed.contains("C:\\Users\\Alice"));
        assert!(!scrubbed.contains("-1001234567890"));
        assert!(!scrubbed.contains("987654321"));
        assert!(!scrubbed.contains("token=abc"));
        assert!(!scrubbed.contains("sig=999"));

        assert!(scrubbed.contains("Bearer [REDACTED]"));
        assert!(scrubbed.contains("[REDACTED_JWT]"));
        assert!(scrubbed.contains("[REDACTED_BOT_TOKEN]"));
        assert!(scrubbed.contains("[REDACTED_EMAIL]"));
        assert!(scrubbed.contains("[REDACTED_PHONE]"));
        assert!(scrubbed.contains("[REDACTED_PATH]"));
        assert!(scrubbed.contains("[REDACTED_ID]"));
        assert!(scrubbed.contains("?[REDACTED]"));
    }

    #[test]
    fn test_log_ring_buffer_eviction_and_snapshot_shape() {
        let store = TelemetryStore::new();
        for i in 0..40 {
            store.record_info("stream", &format!("info-{i}"));
        }
        for i in 0..60 {
            let mut meta = BTreeMap::new();
            meta.insert("dc_id".to_string(), serde_json::json!(1));
            meta.insert("token".to_string(), serde_json::json!("drop-me"));
            store.record_log(
                "error",
                "stream",
                Some("E_RPC"),
                &format!("err-{i}"),
                None,
                Some(meta),
            );
        }

        let snap = store.logs_snapshot("android-install-1", "0.1.0");
        assert_eq!(snap.context_info.len(), MAX_CONTEXT_INFO_LOGS);
        assert_eq!(snap.context_info.first().unwrap().message, "info-10");
        assert_eq!(snap.context_info.last().unwrap().message, "info-39");

        assert_eq!(snap.logs.len(), MAX_ERROR_LOGS);
        assert_eq!(snap.logs.first().unwrap().message, "err-10");
        assert_eq!(snap.logs.last().unwrap().message, "err-59");

        let value = serde_json::to_value(&snap).expect("serialize logs snapshot");
        assert_eq!(value["install_id"], "android-install-1");
        assert_eq!(value["platform"], "rust");
        assert_eq!(value["app_version"], "0.1.0");
        assert_eq!(value["logs"][0]["level"], "error");
        assert_eq!(value["logs"][0]["error_code"], "E_RPC");
        assert_eq!(value["logs"][0]["meta"]["dc_id"], 1);
        assert!(value["logs"][0]["meta"].get("token").is_none());
        assert!(value["context_info"][0]["ts_ms"].is_u64());

        let drained = store.drain_logs_snapshot("android-install-1", "0.1.0");
        assert_eq!(drained.logs.len(), MAX_ERROR_LOGS);
        assert_eq!(
            store.logs_snapshot("android-install-1", "0.1.0").logs.len(),
            0
        );
        assert_eq!(
            store
                .logs_snapshot("android-install-1", "0.1.0")
                .context_info
                .len(),
            MAX_CONTEXT_INFO_LOGS
        );
    }

    #[test]
    fn test_rolling_window_percentile_correctness_and_bounds() {
        let mut w = RollingWindow::new(10);
        assert_eq!(w.percentile(50.0), None);
        for v in 1..=20 {
            w.push(v as f64);
        }
        // Bounded to the last 10 values: 11..=20.
        assert_eq!(w.len(), 10);
        assert_eq!(w.capacity(), 10);
        assert!((w.percentile(0.0).unwrap() - 11.0).abs() < 1e-9);
        assert!((w.percentile(50.0).unwrap() - 15.5).abs() < 1e-9);
        assert!((w.percentile(95.0).unwrap() - 19.55).abs() < 1e-9);
        assert!((w.percentile(100.0).unwrap() - 20.0).abs() < 1e-9);
        // Invalid/negative samples are ignored.
        w.push(f64::NAN);
        w.push(-5.0);
        assert_eq!(w.len(), 10);
    }

    #[test]
    fn test_fast_stable_network_classified_excellent() {
        let mut est = NetworkEstimator::with_config(64, 32, std::time::Duration::from_secs(5));
        let t0 = Instant::now();
        // 8 MB/s (512 KiB in 64 ms), low RTT, zero jitter, zero failures.
        for i in 0..10 {
            est.record_network_success_at(
                524_288,
                64,
                t0 + std::time::Duration::from_millis(i * 100),
            );
        }
        let snap = est.snapshot();
        assert_eq!(snap.condition, NetworkCondition::Excellent);
        assert!(snap.throughput.ewma_mbs >= THRESHOLD_EXCELLENT_THROUGHPUT_MBS);
        assert!(snap.latency.ewma_ms <= THRESHOLD_EXCELLENT_RTT_MS);
        assert!(snap.latency.jitter_ms < 5.0);
        assert_eq!(snap.failure_rate, 0.0);
    }

    #[test]
    fn test_slow_stable_network_classified_poor() {
        let mut est = NetworkEstimator::with_config(64, 32, std::time::Duration::from_secs(5));
        let t0 = Instant::now();
        // 512 KiB in 2000 ms => ~0.25 MB/s (< 0.75 MB/s).
        for i in 0..8 {
            est.record_network_success_at(524_288, 2_000, t0 + std::time::Duration::from_secs(i));
        }
        let snap = est.snapshot();
        assert_eq!(snap.condition, NetworkCondition::Poor);
        assert!(snap.throughput.ewma_mbs < THRESHOLD_POOR_THROUGHPUT_MBS);
        assert!(snap.latency.jitter_ms < 1.0);
    }

    #[test]
    fn test_sudden_bandwidth_reduction_ignores_single_outlier_then_adapts() {
        let mut est = NetworkEstimator::with_config(64, 32, std::time::Duration::from_secs(5));
        let t0 = Instant::now();
        for i in 0..6 {
            est.record_network_success_at(
                524_288,
                60,
                t0 + std::time::Duration::from_millis(i * 100),
            );
        }
        assert_eq!(est.condition(), NetworkCondition::Excellent);

        // One sudden slow fetch must NOT immediately flip the profile.
        est.record_network_success_at(524_288, 4_000, t0 + std::time::Duration::from_secs(2));
        assert_eq!(est.condition(), NetworkCondition::Excellent);

        // Sustained slow fetches after dwell time eventually converge to Poor.
        for i in 0..20 {
            est.record_network_success_at(
                524_288,
                4_000,
                t0 + std::time::Duration::from_secs(6 + i),
            );
        }
        assert_eq!(est.condition(), NetworkCondition::Poor);
    }

    #[test]
    fn test_high_latency_and_jitter_classified_unstable() {
        let mut est = NetworkEstimator::with_config(64, 32, std::time::Duration::from_secs(2));
        let t0 = Instant::now();
        // Alternating 150ms and 1800ms keeps EWMA moderate while driving high jitter.
        for i in 0..12 {
            let rtt = if i % 2 == 0 { 150 } else { 1_800 };
            let bytes = 524_288 * 2;
            est.record_network_success_at(bytes, rtt, t0 + std::time::Duration::from_secs(i));
        }
        let snap = est.snapshot();
        assert_eq!(snap.condition, NetworkCondition::Unstable);
        assert!(snap.latency.jitter_ms >= THRESHOLD_UNSTABLE_JITTER_MS);
    }

    #[test]
    fn test_intermittent_failures_classify_unstable_then_poor() {
        let mut est = NetworkEstimator::with_config(64, 20, std::time::Duration::from_secs(2));
        let t0 = Instant::now();
        // 512 KiB in 64 ms => 8.0 MB/s (>= 6.0 MB/s Excellent threshold).
        for i in 0..10 {
            est.record_network_success_at(
                524_288,
                64,
                t0 + std::time::Duration::from_millis(i * 50),
            );
        }
        assert_eq!(est.condition(), NetworkCondition::Excellent);

        // 3 failures out of 13 => ~23% failure rate => Unstable after dwell.
        for i in 0..3 {
            est.record_failure_at(t0 + std::time::Duration::from_secs(3 + i));
        }
        assert_eq!(est.condition(), NetworkCondition::Unstable);

        // Heavy failures drive failure_rate >= 35% => Poor after dwell.
        for i in 0..6 {
            est.record_failure_at(t0 + std::time::Duration::from_secs(8 + i));
        }
        assert_eq!(est.condition(), NetworkCondition::Poor);
    }

    #[test]
    fn test_network_recovery_uses_recovering_state_and_hysteresis() {
        let mut est = NetworkEstimator::with_config(64, 16, std::time::Duration::from_secs(3));
        let t0 = Instant::now();
        for i in 0..6 {
            est.record_network_success_at(
                524_288,
                3_000,
                t0 + std::time::Duration::from_millis(i * 100),
            );
        }
        assert_eq!(est.condition(), NetworkCondition::Poor);

        // Fast fetches begin: during dwell, stay Poor.
        for i in 0..6 {
            est.record_network_success_at(
                524_288,
                50,
                t0 + std::time::Duration::from_millis(1_000 + i * 100),
            );
        }
        assert_eq!(est.condition(), NetworkCondition::Poor);

        // After dwell, transition into RECOVERING (not directly to Excellent/Good).
        let mut saw_recovering = false;
        for i in 0..10 {
            let cond = est.record_and_get(524_288, 50, t0 + std::time::Duration::from_secs(4 + i));
            if cond == NetworkCondition::Recovering {
                saw_recovering = true;
            }
        }
        assert!(saw_recovering, "must pass through RECOVERING state");
        // After sustained dwell + streak, promotes out of RECOVERING.
        for i in 0..8 {
            est.record_network_success_at(524_288, 50, t0 + std::time::Duration::from_secs(15 + i));
        }
        assert!(matches!(
            est.condition(),
            NetworkCondition::Good | NetworkCondition::Excellent
        ));
    }

    impl NetworkEstimator {
        fn record_and_get(
            &mut self,
            bytes: usize,
            network_latency_ms: u64,
            now: Instant,
        ) -> NetworkCondition {
            self.record_network_success_at(bytes, network_latency_ms, now);
            self.condition()
        }
    }

    #[test]
    fn test_cache_hits_excluded_and_dc_account_isolation() {
        let store = TelemetryStore::new();
        // Cache hits must NOT contribute to network throughput or RTT samples.
        for _ in 0..100 {
            store.record_ram_hit();
            store.record_disk_hit();
            store.record_singleflight_hit();
        }
        let snap0 = store.network_snapshot();
        assert_eq!(snap0.global.throughput.samples, 0);
        assert_eq!(snap0.global.latency.samples, 0);

        // DC 1 on slot 0 is fast; DC 4 on slot 1 is slow; queue wait tracked separately.
        for _ in 0..6 {
            store.record_chunk_success_for_slot(Some(0), 1, 524_288, 60, Some(15));
            store.record_chunk_success_for_slot(Some(1), 4, 524_288, 2_500, Some(400));
        }

        let snap = store.network_snapshot();
        assert_eq!(snap.per_dc.len(), 2);
        assert_eq!(snap.per_account.len(), 2);
        assert_eq!(snap.per_dc[&1].condition, NetworkCondition::Excellent);
        assert_eq!(snap.per_dc[&4].condition, NetworkCondition::Poor);
        assert!((snap.per_dc[&1].latency.ewma_ms - 60.0).abs() < 1.0);
        assert!((snap.per_dc[&1].latency.queue_wait_ewma_ms - 15.0).abs() < 1.0);
        assert!((snap.per_dc[&4].latency.ewma_ms - 2_500.0).abs() < 1.0);
        assert!((snap.per_dc[&4].latency.queue_wait_ewma_ms - 400.0).abs() < 1.0);
        assert_eq!(snap.per_account[&0].condition, NetworkCondition::Excellent);
        assert_eq!(snap.per_account[&1].condition, NetworkCondition::Poor);
    }

    #[test]
    fn test_concurrent_estimator_updates_and_memory_bounds() {
        let store = Arc::new(TelemetryStore::new());
        let mut handles = Vec::new();
        for t in 0..8usize {
            let st = Arc::clone(&store);
            handles.push(std::thread::spawn(move || {
                for i in 0..50u64 {
                    let dc = ((t % 3) + 1) as i32;
                    st.record_chunk_success_for_slot(Some(t), dc, 524_288, 80 + (i % 50), Some(10));
                }
            }));
        }
        for h in handles {
            h.join().unwrap();
        }
        let snap = store.network_snapshot();
        assert_eq!(snap.global.throughput.samples, 400);
        assert_eq!(snap.global.latency.samples, 400);
        assert_eq!(snap.per_dc.len(), 3);
        assert_eq!(snap.per_account.len(), 8);

        // Verify rolling windows stay bounded even after > DEFAULT_SAMPLE_WINDOW updates.
        let inner = store.inner.lock().unwrap();
        assert_eq!(
            inner.network_estimator.throughput.window_len(),
            DEFAULT_SAMPLE_WINDOW
        );
        assert_eq!(
            inner.network_estimator.latency.window_len(),
            DEFAULT_SAMPLE_WINDOW
        );
        assert!(inner.network_estimator.outcomes.len() <= DEFAULT_OUTCOME_WINDOW);

        // Verify DC/account estimator map caps are enforced.
        drop(inner);
        for d in 100..150 {
            store.record_chunk_success_for_slot(Some(d as usize), d, 1024, 100, None);
        }
        let inner = store.inner.lock().unwrap();
        assert!(inner.dc_estimators.len() <= MAX_DC_ESTIMATORS);
        assert!(inner.account_estimators.len() <= MAX_ACCOUNT_ESTIMATORS);
    }
}
