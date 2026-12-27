# 08 — Long-Run Stability Status

## Verified Live & Automated
- **Desktop Rust (`rust_core`):** `cargo fmt --check`, `cargo clippy --all-targets -- -D warnings`, `cargo test --locked` (**23/23 passed**), release build deployed & SHA256 verified.
- **Backend Python:** `ruff check` clean; streaming `pytest` (**43/43 passed in `9.19s`**).
- **Android Rust (`android/tg_core_rust`):** `cargo fmt --check`, `cargo clippy --all-targets -- -D warnings`, `cargo test --locked` (**49/49 passed**).
- **Android Gradle:** `:app:testTvDebugUnitTest :app:testPhoneDebugUnitTest :app:lintTvDebug` (**`BUILD SUCCESSFUL in 6m 19s`**, **54/54 TV**, **54/54 Phone**, lint PASS).
- **Service restart recovery:** Verified live (`tg-rust-core` reports `process_healthy: true`, `ready: true` once single account registers; `wait_until_ready()` prevents premature HTTP `503`).
- **Operational finding:** Rapid back-to-back restarts (`TimeoutStopSec=3`) or concurrent pytest holding the Telethon SQLite session file trigger `OperationalError: database is locked`.

## Unexecuted Long-Run Scenarios (Explicitly Not Claimed Complete)
- 30-minute continuous playback soak on both `DC=4` and `DC=5`.
- Playback during concurrent background downloads.
- Artificial network slowdown / packet-loss injection and recovery.
- Round 2 of the interleaved A/B matrix and post-patch live restart re-benchmark (currently blocked by external pytest `PID 355238` holding the Telethon SQLite session lock).
