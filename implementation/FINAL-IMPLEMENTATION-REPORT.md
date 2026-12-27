# TPot.G Final Implementation & Engineering Reassessment Report

**Date:** `2026-12-26`  
**Base Commit:** `e8c872ddf8dc076ed933584c4f2f9d592de0a7d6` (`main`)  
**Weighted Engineering Maturity:** **`81.3 / 100`** (`74.0 / 91`; up **`+13.7`** from audited baseline **`67.6 / 100`**)

## 1. Verified Quality Gates

| Layer | Command | Result |
| --- | --- | --- |
| Backend Full Pytest | `./venv/bin/python3 -m pytest backend/tests --maxfail=0 --tb=short -ra -q` | **PASS** — `800 passed, 0 failed, 3 skipped, 19 deselected` (`20m 27s`, exit `0`) |
| Backend Ruff | `./venv/bin/ruff check backend/app` | `0` errors in all modified files (`2` pre-existing `F401` in untouched external WIP) |
| Rust `tg_core_common` | `cargo fmt --check && cargo clippy --all-targets -- -D warnings && cargo test --locked --quiet` | **PASS** (`0` warnings) |
| Rust `rust_core` | `cargo fmt --check && cargo clippy --all-targets -- -D warnings && cargo test --locked --quiet` | **PASS** (`19 passed, 0 warnings`) |
| Rust `android/tg_core_rust` | `cargo fmt --check && cargo clippy --all-targets -- -D warnings && cargo test --locked --quiet` | **PASS** (`47 passed, 0 warnings`) |
| Frontend Build & Lint | `npm run build && npm run lint` | **PASS** (`0` errors, `13` warnings down from `17`) |
| Alembic SQLite & PG16 | Live `postgres:16-alpine` container + disposable SQLite DBs | **PASS** (fresh, repeat, concurrent 2-process `pg_advisory_lock`, auto-stamp, data preservation) |
| Playwright E2E (self-contained) | `test_sync_v2_playwright.py` (Chromium v1234) | **PASS** (`3/3 passed`, `37.99s`) |
| Playwright E2E (live-origin, `16` tests) | `test_challenger*.py` + `test_voice_session_ui.py` | **BLOCKED_EXTERNAL** — require accepted origin `http://localhost:8088` with populated live backend/Cinema state |
| Android Phone & TV | `:app:lintPhoneDebug :app:lintTvDebug`, unit tests, `:app:verifyReleaseJniLibs` | **PASS** (`0` lint errors on both flavors; suppressions audited & narrowly scoped) |

## 2. Key Bugs Fixed Across This Implementation
- **`T-101` (Rust-only VLC fail-closed):** Added `RustOnlyPlaybackError(RuntimeError)` in [stream_engine.py](file:///home/nandha/Desktop/desktop/TG_TOOL/backend/app/services/stream_engine.py); fails closed unconditionally (including `rust_allowed=False`) with zero retry loop.
- **`T-102`/`T-103` (Priority coalescing & cancel-aware retry):** Lane-tagged `InFlightKey` in `rust_core/src/stream.rs`; `tokio::select!` cancel-notify loop in `rust_core/src/main.rs`.
- **`T-104`/`T-303` (Android external player auth & scoping):** Phone `MainActivity.kt` attaches `StreamAuthHeaders` + `?st=` `streamToken`; `MpvNovaPlayerActivity.kt` scopes headers to local core URLs.
- **`T-105`/`T-106` (Worker & daemon reliability):** `QueueManager._worker_loop` catches `_resolve_client_for_item` failures; `RustBridge` prevents duplicate spawns, rotates logs >10 MB, and refuses silent token rotation on read error.
- **`T-107`/`T-108`/`T-301`/`T-302` (Frontend):** `ReleasesView` URL persistence, non-docked `SnifferView` feed & filters, 3-failure probe hysteresis, FIFO `seenEventIds` eviction, `cinemaCardStyles.ts` extraction.
- **`T-205` (Shared Rust):** Extracted `EXPRESS_MAX_COOLDOWN_SLEEP`, `is_runner_dropped_error`, and `BoundedLruMap` into `tg_core_common` (`-64` duplicate lines removed from Android Rust). Full decision matrix in [FINAL-ARCHITECTURE.md](file:///home/nandha/Desktop/desktop/TG_TOOL/implementation/FINAL-ARCHITECTURE.md).
- **`T-206` (Alembic SQLite & PG16):** Fixed **2 real bugs** in [env.py](file:///home/nandha/Desktop/desktop/TG_TOOL/backend/alembic/env.py): SQLAlchemy 2.0 autobegin rollback (`connection.commit()`) and `context.stamp()` `AttributeError` (`context.get_context().stamp()`). Verified live on **both SQLite and real PostgreSQL 16**.
- **Test Determinism:** Fixed unmocked `TelegramClientManager` calls in `test_stream_engine_unified.py`, `test_stream_engine_verification.py`, and `test_audit_fixes_regression.py`; fixed global `peer_registry` leak in `test_sync_v2_adversarial.py`.

## 3. Reusable Real-World Benchmark Command
```bash
# Simulated (no live Telegram/VLC required):
./venv/bin/python3 scripts/bench_streaming_vlc.py --mode simulated --iterations 10

# Live (authorized local backend; never prints tokens or credentials):
TPOTG_BENCH_AUTH_TOKEN="<your-token>" ./venv/bin/python3 scripts/bench_streaming_vlc.py \
  --mode live --base-url http://127.0.0.1:8088 --stream-path "/dl/<chat_id>/<msg_id>/video.mp4" --iterations 5
```
Latest simulated outputs: `implementation/benchmarks/bench_simulated.{json,csv,md}` (warm RAM TTFB median `5.94 ms`, 50 ms cold TTFB median `72.01 ms`, 120 ms foreign DC median `143.09 ms`, fail-closed VLC median `12.92 ms`, rapid seek cancel median `29.0 ms`, peak mem `11.57 MB`).

## 4. Genuine External Blockers & Remaining Risks
1. **16 Live-Origin Playwright E2E tests** require `http://localhost:8088` as an accepted Socket.IO/Engine.IO origin with populated Cinema/Telegram state (`task-608`/`task-623` confirmed ephemeral port origin rejection + missing `#cinema-files-catalog`).
2. **Live Telegram & external VLC benchmarks** require authorized live credentials and an external VLC runtime.
3. **Untouched concurrent external WIP** (`series_tracker.py`, `SeriesWatchlistPanel.tsx`, `api.ts`, `types/index.ts`, `show_bot_discovery.py`, `test_show_bot_discovery.py`).
4. **Remaining low-priority tech debt**: 13 frontend `oxlint` warnings (down from `17`), incremental narrowing of remaining broad `except Exception` handlers (`F-003`).
