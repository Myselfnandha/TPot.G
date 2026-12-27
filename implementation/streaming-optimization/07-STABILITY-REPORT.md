# 07 — Stability Report

## Automated Verification Executed (Final Tuned Build)
- **Rust Core (`rust_core`):** `cargo fmt --check`, `cargo clippy --all-targets -- -D warnings`, `cargo test --locked`, `cargo build --release --locked`
  - Result: **PASS** — `0` warnings, **23 passed, 0 failed**, release binary built (`54.64s`, SHA256 `cc892262454b1ff34e7850078519e88bc1de1cc421ad759c2375b24d1bfcbfe9`).
- **Backend Lint & Streaming Regression Suite:** `./venv/bin/ruff check backend/app/services/stream_engine.py backend/app/services/rust_bridge.py` + `pytest` (`test_rust_bridge.py`, `test_audit_fixes_regression.py`, `test_stream_engine_unified.py`, `test_stream_engine_verification.py`)
  - Result: **PASS** — `0` ruff errors, **37 passed, 0 failed** (`7.44s`).
- **Simulated Benchmark Harness:** `./venv/bin/python3 scripts/bench_streaming_vlc.py --mode simulated --iterations 10`
  - Result: **PASS** (`run_id: simulated-20261226T133429Z`, peak memory `11.55 MB`).

## Live Deployment & Stability Verification (`task-867`)
- Running binary SHA256 verified identical to `rust_core/target/release/tg-rust-core` (`cc892262454b1ff34e7850078519e88bc1de1cc421ad759c2375b24d1bfcbfe9`, PID `327217`).
- `active_accounts`: **`1`** (single account verified).
- `process_healthy`: **`true`**, `ready`: **`true`** (recovered cleanly at `t=8s` after service restart with `0` HTTP `503`s).
- `adaptive_timeout_enabled`: **`true`**.
- `chunks_requested`: **`56`**, `cache_misses`: **`56`** (exact 1:1 tracking verified).
- `chunks_timed_out`: **`0`**, `chunks_failed`: **`0`**, `flood_waits`: **`0`**, `PyFallback`: **`0`**.
- Temporary `/run/user/<uid>/systemd/user/.../99-ab-bench.conf` drop-ins cleaned up; services running on default **Config D** (`TPOTG_ADAPTIVE_STREAMING=1`, `TPOTG_ADAPTIVE_TIMEOUT=1`).
- Cache bounded at `33` entries / `16,709,648` B (~`15.9 MiB`).

## Remaining Long-Duration Checks (Not Run in This Session)
- Continuous 30-minute playback soak test (DC4 and DC5).
- Playback under concurrent background downloads.
- Artificial network slowdown injection & recovery.
