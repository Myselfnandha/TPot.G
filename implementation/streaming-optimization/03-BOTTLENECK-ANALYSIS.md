# 03 — Bottleneck Analysis

## 1. Confirmed Root Causes (Measured)
1. **Foreign-DC RTT Dominance (Primary Slowness Cause):**
   - Celebrity MasterChef resides on foreign `DC=4` (account home `DC=5`), exhibiting `~2,906.8 ms` average RTT per 512 KiB chunk (`~0.33 MB/s` cold single-account wire speed).
   - The control file resides on home `DC=5`, achieving `~12 ms` cached HTTP TTFB and `~2.0s` cold `libVLC` timeline advancement.
2. **Post-Restart HTTP 503 Race (`rust_bridge.py`):**
   - `is_healthy()` cached `False` for `2.0s` while conflating process liveness (`status: "ok"`) with session readiness (`active_accounts > 0`).
   - `register_session()` did not invalidate the stale negative cache on HTTP 200.
   - `is_healthy()` allocated and closed a new `httpx.AsyncClient` on every probe.
3. **Single-Account High-Latency Pipelining Clamp (`stream_engine.py`):**
   - `dyn_max_in_flight` was clamped to `6` for `healthy_cnt == 1` even when `avg_lat > 1.0s` caused `target_depth` to exceed `6`.
   - `_worker_latency_ewma` was keyed solely by `id(client)`, mixing latency samples across home `DC=5` and foreign `DC=4`.
4. **Hardcoded RPC Timeout & Missing Per-DC Telemetry (`rust_core/src/stream.rs`):**
   - `rpc_timeout_secs` was fixed at `10s` (Express) / `20s` (Bulk) regardless of measured per-DC RTT.
   - `/health` exposed only aggregate counters — no per-DC RTT/error/timeout/FLOOD_WAIT breakdown and no cache hit/miss counters.
5. **Benchmark Infrastructure Contamination (`scripts/bench_streaming_vlc.py`):**
   - Consecutive workloads overwrote `bench_live.json`.
   - HTTP range probes ran *before* `_probe_libvlc_events`, warming the cache prior to the VLC cold probe.
   - No raw sample retention, no documented percentile method, and no actual delivered throughput separate from `aimd_pacer_rate_mbs`.

## 2. Inferred / Secondary Bottlenecks (Not Yet Live-Isolated)
- Higher foreign-DC pipelining depth (`7–10` in-flight 512 KiB chunks) can increase sustained throughput via Little's Law (`BDP = rate × RTT`), **but** must be live-tested on `DC=4` to verify it does not trigger `FLOOD_WAIT` or raise P95 cancel latency.
- `ChunkRingCache::touch_key` uses `VecDeque::iter().position()` (O(N) for `max_entries=256`); negligible at 256 entries, worth revisiting only if cache capacity grows substantially.
