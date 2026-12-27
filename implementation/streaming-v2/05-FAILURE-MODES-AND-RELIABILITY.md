# 05 — Failure Modes & Reliability Findings

## Observed Failure Modes (Measured Live)

1. **Mid-stream `RemoteProtocolError` on Foreign `DC=4` (2/4 CMC trials in Round 1):**
   - `Config D` CMC: peer closed after `524,288 B` of `4,194,304 B` expected.
   - `Config A` CMC: peer closed after `1,048,576 B` of `4,194,304 B` expected.
   - Consistent with Rust-only VLC fail-closed behavior (`RustOnlyPlaybackError`) terminating the HTTP stream cleanly rather than silently falling back to Telethon.
2. **Cold `tg-rust-core` `ready=false` timeout after rapid back-to-back systemd restarts:**
   - Step 5 of `run_interleaved_ab_v2.py` hit the `45s` readiness timeout on `GET http://127.0.0.1:8099/health` (`ready: false, active_accounts: 0`).
   - Exact root cause from `journalctl`: `WARNI [telegram_client] MTProto connect error (network may be switching): OperationalError: database is locked` (Telethon persistent SQLite session lock overlap under `TimeoutStopSec=3` during back-to-back restarts). Not a drop-in leak (verified `/run/user/1001/systemd/user/*.d/` empty after `finally:`).
3. **Unobserved Pre-Wire `ensure_dc_authed` Delay (Fixed):**
   - Previously masked inside `TTFB - rust_wire_ms` (`3,561.3 ms` to `5,281.7 ms` on cold `DC=4`).
   - Now explicitly recorded as `ChunkTimingMetrics.t_dc_auth_ms` and logged as `auth=...ms`.
4. **Tail Anchor Off-by-One Miss (Fixed):**
   - `_prefetch_dual_anchors()` calculated `(file_size // anchor_sz - 1) * anchor_sz`, missing VLC's final-chunk Cues probe on both CMC and Control files by `512 KiB`.
   - Fixed to `((file_size - 1) // anchor_sz) * anchor_sz`.
5. **Single-Account Duplicate Head Fetch (Fixed):**
   - `_prefetch_dual_anchors()` launched an un-deduplicated `head_anchor` fetch `500 ms` into playback even when `len(active_clients) == 1` and `chunk 0` was already in flight on the same account.
   - Fixed by guarding `head_anchor` prefetch with `len(active_clients) > 1`.

## Invariants Preserved
- **Single-account only** (`active_accounts == 1`)
- **Rust-only VLC playback** (no Telethon fallback on `is_media_player=True`)
- **Strict `FLOOD_WAIT` compliance** (`0` flood waits observed in all completed live probes)
- **Latest-seek-wins** generation cancellation (`gen_stop_event` + Rust 409 Conflict)
- **Bounded memory caches** (`ChunkRingCache` + `stream_buffer` + `stream_cache_service`)
