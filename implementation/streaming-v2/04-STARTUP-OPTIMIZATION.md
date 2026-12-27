# 04 — Startup Optimization

## Cold-Start Critical Path Findings
1. **Hidden `3.5–5.3s` cross-DC authorization overhead:**
   - On cold `DC=4`, `ensure_dc_authed()` ran *before* `t_wire_start` was reset, masking `5,281.7 ms` in the `19:17` trace and `3,561.3 ms` in interleaved Config B.
   - Instrumented via `ChunkTimingMetrics.t_dc_auth_ms` and logged as `auth=...ms` in `backend/app/services/stream_engine.py`.
2. **Startup readiness separation (`rust_bridge.py`):**
   - Separated `process_healthy` from `ready` (`active_accounts > 0`).
   - Invalidated stale negative health cache immediately on `register_session()` HTTP 200.
   - Added bounded, cancellation-aware `wait_until_ready(timeout_s=5.0, cancel_event=stop_event)` to prevent post-restart HTTP `503`s.
3. **Eliminated duplicate single-account `chunk 0` fetch (`stream_engine.py`):**
   - `_prefetch_dual_anchors()` now guards `head_anchor` with `len(active_clients) > 1`.
4. **Conservative startup scheduling (bounded feedback controller):**
   - `next_to_deliver == 0` uses `1` in-flight RPC (full single-socket bandwidth to head chunk).
   - `next_to_deliver <= 2` uses `2` in-flight RPCs.
   - Scales `fb_single_cap` (`4–8`) only during proven sequential playback (`next_to_deliver >= 4`) with hysteresis and immediate congestion backoff.
5. **Android TV player startup fixes:**
   - `android/tg_core_rust/src/stream.rs`: backgrounded disk-cache write off the first-byte hot path.
   - `ExoPlayerEngine.kt` / `TvPlayerScreen.kt`: `DefaultLoadControl` playback start `1.5s` (down from default), removed `Connection: close`.
   - `LibMpvEngine.kt`: `cache-pause-initial=no`, `stream-buffer-size=2MiB`, `vd-lavc-fast=yes`.
