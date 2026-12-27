# 09 — Remaining Limitations & Next Steps

## Measured Limitations
1. **Foreign `DC=4` RTT is the dominant physical bottleneck:**
   Single-account cross-DC latency ranged from `375.7 ms` to `18,513.7 ms` across live runs, and even home `DC=5` swung `4.3x` (`325.7 ms` to `1,389.6 ms` EWMA). No Python/Rust tuning eliminates Telegram cross-DC round-trip time.
2. **Unbounded `Range=bytes=0-` probe read-ahead waste (`3.8–11.5 MiB`):**
   Fixing `_prefetch_dual_anchors()` removes the duplicate single-account head RPC and fixes the tail off-by-one miss, but `pipelined_chunk_producer()` still ramps up speculative chunks after `chunk 0` completes on unbounded `bytes=0-` requests before VLC emits its tail Cues seek (`500ms–4.1s` later).
   - **Recommended next optimization (future PR):** hold `allowed_in_flight = 1` (or `2`) until `next_to_deliver >= 2` or the player has passed the initial MKV probe window (e.g., `start > 0` or >`2s` continuous delivery), then ramp to `fb_single_cap`. Measure live wasted bytes before/after once session stability allows.
3. **Cold `ensure_dc_authed(DC=4)` latency (`3.5–5.3s`):**
   Now explicitly visible via `t_dc_auth_ms`. It is amortized per process lifetime once DC=4 auth succeeds; pre-warming known secondary DCs at startup (only if needed) would trade idle TCP connections for faster first play.
4. **Rapid systemd restart SQLite contention:**
   Back-to-back restarts under `TimeoutStopSec=3` triggered `OperationalError: database is locked` on Telethon's SQLite session during step 5 of the benchmark.

## Unexecuted Long-Run Validation
- 30-minute continuous playback soak (desktop VLC on both `DC=4` and `DC=5`)
- 24-hour memory/RSS/FD leak check
- Multi-round (`n >= 5`) interleaved benchmark with `>=10s` cooldown between restarts
