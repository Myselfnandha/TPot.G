# 04 — Optimization Decisions Matrix

All optimizations are **generic** (zero hardcoded DC4/DC5/filename/channel logic), preserve **single-account streaming**, **Rust-only VLC**, **latest-seek-wins cancellation**, and **strict `FLOOD_WAIT` compliance**.

| # | Optimization | Decision | Feature Flag / Mechanism | Rationale |
| --- | --- | --- | --- | --- |
| 1 | Adaptive read-ahead / BDP concurrency for high-RTT single-account | **IMPLEMENTED** | `TPOTG_ADAPTIVE_STREAMING=1` (default on) | Scales `dyn_max_in_flight` from `6` up to `min(10, 6 + int(avg_lat))` only when `avg_lat > 1.0s` and not cooling down. Zero change on low-RTT DCs (`<=1.0s`). |
| 2 | Per-DC latency EWMA isolation (Python) | **IMPLEMENTED** | `_dc_latency_ewma[(dc_id, id(client))]` | Prevents fast home-DC samples from polluting slow foreign-DC estimates (and vice versa). |
| 3 | Per-DC performance history & slow-request detection (Rust) | **IMPLEMENTED** | Always on (additive `/health` fields) | Tracks EWMA/min/max RTT, requests, completed, errors, timeouts, flood_waits, cache hits/misses, bytes, slow_requests per DC. |
| 4 | Adaptive RPC timeout budgets (Rust) | **IMPLEMENTED** | `TPOTG_ADAPTIVE_TIMEOUT=1` (default on) | Express `clamp(ewma_s * 4.5, 10, 20)`, Bulk `clamp(ewma_s * 5.0, 20, 35)`. Prevents spurious timeout churn on high-RTT foreign DCs. |
| 5 | Cache hit/miss/byte counters in `ChunkRingCache` | **IMPLEMENTED** | Always on (additive `/health` fields) | Exposes real cache efficiency without unbounded memory growth. |
| 6 | Startup readiness separation & negative-cache invalidation | **IMPLEMENTED** | `rust_bridge.wait_until_ready()` | Separates `process_healthy` from `ready`; invalidates stale negative cache on `register_session()`; eliminates post-restart HTTP `503` race. |
| 7 | Reuse persistent `httpx.AsyncClient` in `is_healthy()` | **IMPLEMENTED** | `self._get_client()` | Eliminates TCP/client churn on every 2s probe. |
| 8 | Strict `FLOOD_WAIT` fail-fast on Express lane | **PRESERVED (prior)** | `EXPRESS_MAX_COOLDOWN_SLEEP = 2s` | Never issues premature RPC before server-imposed deadline expires. |
| 9 | Single-DC `AUTH_KEY_UNREGISTERED` eviction | **PRESERVED (prior)** | `clear_authed_dc()` | Keeps healthy DC authorizations warm when one DC re-auths. |
| 10 | Lane-tagged singleflight deduplication | **PRESERVED (prior)** | `(ChunkKey, Option<lane_tag>)` | Prevents Express seeks from inheriting Bulk timeouts. |
| 11 | Multi-account pooling | **REJECTED (constraint)** | N/A | Violates single-account requirement. |
| 12 | Silent Telethon fallback for VLC | **REJECTED (constraint)** | `RustOnlyPlaybackError` | Violates Rust-only VLC requirement. |
| 13 | O(1) linked-list LRU replacement in `ChunkRingCache` | **DEFERRED** | N/A | `VecDeque` scan at `max_entries=256` is sub-microsecond compared to `10–2900ms` network RTT. |
| 14 | Hardcoded DC4/DC5 tuning | **REJECTED (constraint)** | N/A | All logic is driven strictly by measured per-DC RTT. |
