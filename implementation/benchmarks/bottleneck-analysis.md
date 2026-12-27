# Single-Account Streaming Bottleneck Analysis

## 1. Confirmed & Fixed Bugs (Pre-Deployment)
1. **Desktop `FLOOD_WAIT` Compliance Bug (`rust_core/src/safety.rs`, fixed):**
   - Previously, `wait_for_slot_scoped` slept `EXPRESS_MAX_COOLDOWN_SLEEP` (`2s`) and returned `()`, **allowing `GetFile` RPCs to fire before a server-imposed `FLOOD_WAIT` expired**.
   - Now matches Android `tg_core_rust/src/safety.rs`: returns `Err(remaining_secs)` immediately on the Express lane when `remaining > 2s`, and `stream.rs` / `upload.rs` return `Err("FLOOD_WAIT_{wait_secs}: Account cooling down")` without issuing any premature Telegram RPC.
   - Bulk lane continues sleeping the full server-imposed cooldown.
2. **Over-broad DC Authorization Eviction (`rust_core/src/stream.rs`, fixed):**
   - `AUTH_KEY_UNREGISTERED` previously wiped **all** cached DC authorizations for the account (`clear_authed_dcs`).
   - Now calls `clear_authed_dc(tenant_id, account_idx, dc_id)`, preserving healthy foreign DCs under the same single account.
3. **Fail-Closed Rust-Only VLC Retry Loop (`backend/app/services/stream_engine.py`, fixed):**
   - `RustOnlyPlaybackError` aborts immediately instead of retrying 6× through `pipelined_chunk_producer()`.

## 2. Player-Level Benchmarking Gap Resolved
- `scripts/bench_streaming_vlc.py` now loads `/usr/lib/libvlc.so.5` directly via `ctypes` (`_probe_libvlc_events`), recording:
  - `init_ms`, `opening_ms`, `buffering_ms`, `playing_ms`, `vout_ms`, `first_timeline_advance_ms`, `error_ms`.
- Replaced the fixed `--run-time=2` duration approximation (`vlc_process_run_2s_ms`).

## 3. Live Deployment & Pending Real-World Matrix
- `tg-rust-core.service` (systemd user unit, PID `273517`) is still running the earlier binary built at `18:19`.
- Newly built release binary: `rust_core/target/release/tg-rust-core` (with strict `FLOOD_WAIT` compliance + single-DC eviction).
- Safe restart command (awaiting user authorization):
  ```bash
  systemctl --user restart tg-rust-core.service && systemctl --user status tg-rust-core.service --no-pager
  curl -sf http://127.0.0.1:8099/health
  ```
- Before/after live benchmarks on **Celebrity MasterChef** (remote DC stress test) and a normal-server control file remain **pending live service restart + authorized stream path**.
