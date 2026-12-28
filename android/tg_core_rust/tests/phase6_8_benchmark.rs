//! Phase 6.8 — Controlled Network Simulation & Fixed-vs-Adaptive Benchmark.
//!
//! Runs deterministic mock-network simulations (NOT real Telegram wire traffic
//! and NOT physical Android TV device tests) comparing:
//! - TEST A (Fixed): `AdaptiveScheduler` disabled (baseline FIFO / semaphore).
//! - TEST B (Adaptive): `AdaptiveScheduler` enabled with `NetworkEstimator` +
//!   `AdaptivePlaybackPolicy` + P0 reserve + fairness quota.

use std::sync::Arc;
use std::time::{Duration, Instant};

use tg_core::cache::{DiskLruCache, RamRingCache};
use tg_core::policy::{
    AdaptivePlaybackPolicy, MediaConsumptionEstimator, PlaybackBufferSnapshot, PlaybackState,
    SchedulerSnapshot,
};
use tg_core::safety::AntiBanPacer;
use tg_core::stream::{FetchPriority, StreamEngine};
use tg_core::telemetry::{NetworkCondition, NetworkEstimator, RollingWindow, TelemetryStore};

fn make_engine(max_bulk: usize, per_account: usize) -> Arc<StreamEngine> {
    let dir = std::env::temp_dir().join(format!(
        "tg_core_p68_{}_{}",
        std::process::id(),
        std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .unwrap_or_default()
            .as_nanos()
    ));
    let ram = Arc::new(RamRingCache::new(4 * 1024 * 1024));
    let disk = Arc::new(DiskLruCache::new(&dir, 4).expect("disk cache"));
    let pacer = Arc::new(AntiBanPacer::new(10.0, 20.0, 16.0));
    let telemetry = Arc::new(TelemetryStore::new());
    Arc::new(StreamEngine::with_limits_and_telemetry(
        ram,
        disk,
        pacer,
        telemetry,
        max_bulk,
        per_account,
    ))
}

#[derive(Clone, Copy)]
struct NetworkProfile {
    name: &'static str,
    rtt_ms: u64,
    jitter_ms: u64,
    bytes_per_fetch: usize,
    failure_every: Option<usize>,
}

const PROFILES: &[NetworkProfile] = &[
    NetworkProfile {
        name: "A_EXCELLENT_STABLE",
        rtt_ms: 50,
        jitter_ms: 5,
        bytes_per_fetch: 524_288,
        failure_every: None,
    },
    NetworkProfile {
        name: "B_GOOD_STABLE",
        rtt_ms: 180,
        jitter_ms: 20,
        bytes_per_fetch: 524_288,
        failure_every: None,
    },
    NetworkProfile {
        name: "C_MODERATE_BW",
        rtt_ms: 450,
        jitter_ms: 40,
        bytes_per_fetch: 524_288,
        failure_every: None,
    },
    NetworkProfile {
        name: "D_LOW_BW",
        rtt_ms: 1_800,
        jitter_ms: 120,
        bytes_per_fetch: 524_288,
        failure_every: None,
    },
    NetworkProfile {
        name: "G_HIGH_JITTER",
        rtt_ms: 200,
        jitter_ms: 1_400,
        bytes_per_fetch: 524_288,
        failure_every: None,
    },
    NetworkProfile {
        name: "H_INTERMITTENT_FAIL",
        rtt_ms: 250,
        jitter_ms: 30,
        bytes_per_fetch: 524_288,
        failure_every: Some(4),
    },
];

/// Measures P0 admission latency under contending P2/P3 prefetch load for
/// Fixed (disabled) vs Adaptive (enabled) scheduler modes.
async fn measure_p0_wait_ms(
    adaptive_enabled: bool,
    bg_count: usize,
    p0_count: usize,
) -> (f64, f64, f64, u64) {
    let engine = make_engine(3, 3);
    engine.set_adaptive_scheduler_enabled(adaptive_enabled);

    // Semaphore simulating the baseline fixed concurrency cap of 3 when disabled.
    let fixed_sem = Arc::new(tokio::sync::Semaphore::new(3));
    let mut bg_handles = Vec::new();
    for _ in 0..bg_count {
        let eng = Arc::clone(&engine);
        let sem = Arc::clone(&fixed_sem);
        bg_handles.push(tokio::spawn(async move {
            let _adaptive_permit = eng
                .adaptive_scheduler
                .acquire(FetchPriority::P3, 1, 0)
                .await;
            let _fixed_permit = if !adaptive_enabled {
                Some(sem.acquire().await.unwrap())
            } else {
                None
            };
            tokio::time::sleep(Duration::from_millis(30)).await;
        }));
    }

    // Let background P3 work saturate all non-reserved capacity.
    tokio::time::sleep(Duration::from_millis(5)).await;

    let mut p0_waits = RollingWindow::new(64);
    let mut p0_handles = Vec::new();
    for _ in 0..p0_count {
        let eng = Arc::clone(&engine);
        let sem = Arc::clone(&fixed_sem);
        p0_handles.push(tokio::spawn(async move {
            let start = Instant::now();
            let _adaptive_permit = eng
                .adaptive_scheduler
                .acquire(FetchPriority::P0, 1, 0)
                .await;
            let _fixed_permit = if !adaptive_enabled {
                Some(sem.acquire().await.unwrap())
            } else {
                None
            };
            let wait_ms = start.elapsed().as_secs_f64() * 1_000.0;
            tokio::time::sleep(Duration::from_millis(10)).await;
            wait_ms
        }));
    }

    for h in p0_handles {
        p0_waits.push(h.await.unwrap());
    }
    for h in bg_handles {
        h.await.unwrap();
    }

    let p50 = p0_waits.percentile(50.0).unwrap_or(0.0);
    let p95 = p0_waits.percentile(95.0).unwrap_or(0.0);
    let p99 = p0_waits.percentile(99.0).unwrap_or(0.0);
    let active_after = engine.adaptive_scheduler.active_global() as u64;
    (p50, p95, p99, active_after)
}

#[tokio::test]
async fn test_phase6_8_fixed_vs_adaptive_p0_wait_comparison() {
    let (f_p50, f_p95, f_p99, f_leak) = measure_p0_wait_ms(false, 6, 4).await;
    let (a_p50, a_p95, a_p99, a_leak) = measure_p0_wait_ms(true, 6, 4).await;

    println!(
        "PHASE6_8_BENCH fixed_p0_wait_ms=({f_p50:.1}/{f_p95:.1}/{f_p99:.1}) adaptive_p0_wait_ms=({a_p50:.1}/{a_p95:.1}/{a_p99:.1}) leaks=({f_leak}/{a_leak})"
    );

    // No leaked permits in either mode.
    assert_eq!(f_leak, 0);
    assert_eq!(a_leak, 0);
    // Adaptive P0 reserved capacity + priority dispatch must beat or match fixed FIFO on P50.
    assert!(
        a_p50 <= f_p50,
        "expected adaptive P50 ({a_p50:.1}ms) <= fixed P50 ({f_p50:.1}ms)"
    );
}

#[test]
fn test_phase6_8_network_profiles_and_policy_matrix() {
    let mut t0 = Instant::now();
    for p in PROFILES {
        let mut net_est = NetworkEstimator::with_config(64, 32, Duration::from_secs(0));
        let mut cons = MediaConsumptionEstimator::new(64);
        cons.set_declared_bitrate_bits_per_sec(Some(8_000_000)); // 1 MB/s HD baseline
        for _ in 0..6 {
            cons.record_consumption(1_000_000, 1_000, 1.0);
        }
        let mut policy = AdaptivePlaybackPolicy::new(Duration::from_secs(0));

        for i in 0..12usize {
            let now = t0 + Duration::from_millis((i as u64) * 500);
            if p.failure_every.is_some_and(|n| (i + 1) % n == 0) {
                net_est.record_failure_at(now);
            } else {
                let rtt = if i % 2 == 0 {
                    p.rtt_ms
                } else {
                    p.rtt_ms + p.jitter_ms
                };
                net_est.record_network_success_at(p.bytes_per_fetch, rtt, now);
            }
        }
        let snap = net_est.snapshot_at(t0 + Duration::from_secs(6));
        let rec = policy.evaluate_at(
            &snap,
            &PlaybackBufferSnapshot {
                buffer_ahead_ms: 8_000,
                ..Default::default()
            },
            &cons.snapshot(),
            &SchedulerSnapshot {
                max_concurrency: 4,
                ..Default::default()
            },
            PlaybackState::Normal,
            t0 + Duration::from_secs(6),
        );
        println!(
            "PHASE6_8_PROFILE name={} cond={:?} mode={:?} prefetch={} conc={} timeout={}s headroom={:?} ewma_mbs={:.2} rtt_p95={:.0}ms",
            p.name,
            snap.condition,
            rec.effective_mode,
            rec.prefetch_page_depth,
            rec.recommended_concurrency,
            rec.request_timeout_secs,
            rec.bandwidth_headroom_ratio,
            snap.throughput.ewma_mbs,
            snap.latency.p95_ms
        );
        // Hard safety invariants across every profile:
        assert!(rec.recommended_concurrency >= 1 && rec.recommended_concurrency <= 4);
        assert!(rec.prefetch_page_depth <= 6);
        assert!(rec.request_timeout_secs >= 8 && rec.request_timeout_secs <= 24);
        if snap.condition == NetworkCondition::Poor {
            assert!(rec.prefetch_page_depth <= 1);
            assert_eq!(rec.critical_priority, 0);
        }
        t0 += Duration::from_secs(10);
    }
}

#[test]
fn test_phase6_8_sudden_drop_recovery_and_reversibility() {
    let engine = make_engine(4, 4);
    engine.set_adaptive_scheduler_enabled(true);
    let t0 = Instant::now();
    let mut est = NetworkEstimator::with_config(64, 16, Duration::from_secs(2));
    let mut policy = AdaptivePlaybackPolicy::new(Duration::from_secs(0));
    let mut cons = MediaConsumptionEstimator::new(32);
    for _ in 0..6 {
        cons.record_consumption(1_000_000, 1_000, 1.0);
    }

    // Start fast (Excellent).
    for i in 0..6 {
        est.record_network_success_at(524_288, 60, t0 + Duration::from_millis(i * 100));
    }
    assert_eq!(est.condition(), NetworkCondition::Excellent);

    // Sudden degradation -> Poor -> policy cuts prefetch to 0/1 and prioritizes P0.
    for i in 0..20 {
        est.record_network_success_at(524_288, 4_000, t0 + Duration::from_secs(3 + i));
    }
    let bad = est.snapshot_at(t0 + Duration::from_secs(23));
    assert_eq!(bad.condition, NetworkCondition::Poor);
    let rec_bad = policy.evaluate_at(
        &bad,
        &PlaybackBufferSnapshot {
            buffer_ahead_ms: 1_500,
            is_buffering: true,
            ..Default::default()
        },
        &cons.snapshot(),
        &engine.scheduler_snapshot(),
        PlaybackState::Normal,
        t0 + Duration::from_secs(23),
    );
    engine.apply_policy_recommendation(&rec_bad);
    assert_eq!(rec_bad.effective_mode, PlaybackState::SevereInterruption);
    assert_eq!(engine.adaptive_scheduler.effective_prefetch_depth(), 0);
    assert_eq!(engine.scheduler_snapshot().max_concurrency, 1);

    // Immediate revert to fixed mode restores full baseline concurrency and lookahead.
    engine.set_adaptive_scheduler_enabled(false);
    assert!(!engine.is_adaptive_scheduler_enabled());
    assert_eq!(engine.adaptive_scheduler.effective_prefetch_depth(), 6);
    assert_eq!(engine.scheduler_snapshot().max_concurrency, 4);
}
