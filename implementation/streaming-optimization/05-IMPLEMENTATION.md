# 05 — Implementation Summary

## Files Modified

### 1. [scripts/bench_streaming_vlc.py](file:///home/nandha/Desktop/desktop/TG_TOOL/scripts/bench_streaming_vlc.py) (Phase 1)
- Added unique timestamped `run_id` (`<workload>-YYYYMMDDTHHMMSSZ`) saved under `implementation/benchmarks/runs/<run_id>.{json,csv,md}` alongside `bench_<workload>.{json,csv,md}` so consecutive runs never overwrite each other.
- Added `--workload`, `--scenario {all,cold,warm,seeks,libvlc}`, and `--rust-health-url`.
- Moved `_probe_libvlc_events()` **before** HTTP `Range` probes when `--scenario all` so HTTP probes cannot warm the cache ahead of the VLC cold probe.
- Added `rust_health_delta` (including `dc_metrics_after` / `dc_metrics_delta`, `cache_hits`, `cache_misses`), independent `delivered_throughput_mbs`, raw `samples_ms`, documented `nearest-rank` percentile calculation, and benchmark process CPU/RSS counters.
- Added optional `TPOTG_BENCH_STREAM_TOKEN` (`?st=` query param) for authenticated `libVLC` probing without printing or persisting tokens/URLs.

### 2. [backend/app/services/rust_bridge.py](file:///home/nandha/Desktop/desktop/TG_TOOL/backend/app/services/rust_bridge.py) (Phase 2)
- Separated process health (`_process_healthy`) from streaming readiness (`_cached_healthy` / `ready`) in `is_healthy(force_refresh=False)`.
- Replaced per-probe `httpx.AsyncClient()` creation/teardown with persistent `self._get_client()`.
- Immediately invalidated stale negative health cache on HTTP 200 success in `register_session()`, and invalidated `_last_health_time` on `unregister_session()`.
- Added bounded, cancellation-aware `wait_until_ready(timeout_s=5.0, cancel_event=None)` awaiting singleflight `_register_task` without duplicate session registrations or retry storms.

### 3. [backend/app/services/stream_engine.py](file:///home/nandha/Desktop/desktop/TG_TOOL/backend/app/services/stream_engine.py) (Phase 2 & Phase 3)
- Added missing `import os`.
- Wired `rust_bridge.wait_until_ready(timeout_s=5.0, cancel_event=stop_event)` for VLC/media-player initial readiness (preserving fail-closed `RustOnlyPlaybackError`).
- Added `_dc_latency_ewma` keyed by `(dc_id, id(client))` so home and foreign DCs maintain independent RTT estimates.
- Added feature-flagged adaptive high-latency single-account pipelining (`TPOTG_ADAPTIVE_STREAMING`, default `1`): allows `dyn_max_in_flight` up to `min(10, 6 + int(avg_lat))` only when `healthy_cnt == 1`, `avg_lat > 1.0`, and account is not cooling down. Low-RTT DCs (`<=1.0s`) are untouched.

### 4. [rust_core/src/stream.rs](file:///home/nandha/Desktop/desktop/TG_TOOL/rust_core/src/stream.rs) (Phase 3)
- Added `DcMetrics` and `DcMetricsSnapshot` tracking per-DC `requests`, `completed`, `errors`, `timeouts`, `flood_waits`, `cache_hits`, `cache_misses`, `bytes_delivered`, `slow_requests`, `ewma_rtt_ms`, `min_rtt_ms`, `max_rtt_ms`.
- Added `AtomicU64` hit/miss counters and `stats()` on `ChunkRingCache`.
- Added `adaptive_timeout_secs(dc_id, is_express)` controlled by `TPOTG_ADAPTIVE_TIMEOUT` (default `true`): Express `clamp(ewma_s * 4.5, 10, 20)`, Bulk `clamp(ewma_s * 5.0, 20, 35)`.
- Added slow-request detection (`elapsed_ms > max(3000.0, ewma_rtt_ms * 2.5)` when `completed >= 3`).
- Added unit tests `test_adaptive_timeout_and_per_dc_metrics` and `test_chunk_ring_cache_hit_miss_counters`.

### 5. [rust_core/src/main.rs](file:///home/nandha/Desktop/desktop/TG_TOOL/rust_core/src/main.rs) (Phase 2 & Phase 3)
- Extended `HealthResponse` (fully additive/backward-compatible) with `process_healthy`, `ready`, `cache_hits`, `cache_misses`, `cache_hit_ratio`, `cache_entries`, `cache_bytes`, `adaptive_timeout_enabled`, and `dc_metrics`.
