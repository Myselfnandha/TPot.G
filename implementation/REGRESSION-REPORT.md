# Regression Report — Fresh Complete Quality Gate

Generated: `2026-12-26`

## 1. Fresh Complete Quality Gate Results

| Layer | Command | Exit | Result |
| --- | --- | ---: | --- |
| Backend Full Pytest | `./venv/bin/python3 -m pytest backend/tests --maxfail=0 --tb=short -ra -q` | `0` | **800 passed, 0 failed, 3 skipped, 19 deselected** (`20m 27s`) |
| Backend Ruff | `./venv/bin/ruff check backend/app` | `1` | `0` errors in all modified files; `2` pre-existing `F401` in untouched external WIP (`series_tracker.py:17`, `show_bot_discovery.py:36`) |
| Playwright E2E (self-contained) | `./venv/bin/python3 -m pytest backend/tests/test_sync_v2_playwright.py -m playwright -v --tb=short` | `0` | **3 passed, 0 failed** (`37.99s`, Chromium v1234) |
| Playwright E2E (live-auth) | `test_challenger*.py` + `test_voice_session_ui.py` (`16` tests) | `0` | `16 skipped` under isolated empty pytest DB (require authenticated `AppUser` on `http://localhost:8088`; live DB untouched) |
| Rust Shared (`tg_core_common`) | `cargo fmt --check && cargo clippy --all-targets -- -D warnings && cargo test --locked --quiet` | `0` | **PASS** (`0` warnings, `0` errors) |
| Rust Desktop (`rust_core`) | `cargo fmt --check && cargo clippy --all-targets -- -D warnings && cargo test --locked --quiet` | `0` | **PASS** (`19 passed, 0 failed, 0 warnings`) |
| Rust Android (`android/tg_core_rust`) | `cargo fmt --check && cargo clippy --all-targets -- -D warnings && cargo test --locked --quiet` | `0` | **PASS** (`47 passed, 0 failed, 0 warnings`) |
| Frontend Build & Lint | `npm run build && npm run lint` | `0` | **PASS** (`0` errors, `14` warnings) |
| Alembic Migrations (`env.py` fix) | Fresh SQLite / Repeat SQLite / Pre-existing `create_all` Stamp / Offline Postgres SQL | `0` | **ALL PASS** (`REV: [('ae9b4dcc8a72',)]`, `9` tables, Postgres SQL `4721` bytes) |
| Android Phone & TV Lint + Unit Tests | Prior verified run (`:app:lintPhoneDebug :app:lintTvDebug`, `:app:testPhoneDebugUnitTest`, `:app:testTvDebugUnitTest`, `:app:verifyReleaseJniLibs`) | `0` | **PASS** (`0` lint errors on both flavors; suppressions audited & narrowly scoped) |

## 2. Backend Pytest Progression
- Initial baseline: `778 passed, 16 failed, 3 skipped, 19 deselected`
- Previous run: `793 passed, 6 failed, 3 skipped, 19 deselected`
- **Fresh complete run (`task-542`): `800 passed, 0 failed, 3 skipped, 19 deselected`**

The 3 skipped tests are in `backend/tests/test_companion_tools_m3.py` (`telegram-fdm-proxy` companion repo is decoupled/not present).

## 3. Root Causes Fixed in This Pass
1. **`stream_engine.py` (`T-101`):** Added `RustOnlyPlaybackError(RuntimeError)` so fail-closed VLC requests abort immediately without 6× retry loops and fail closed even when `rust_allowed=False`.
2. **`backend/alembic/env.py` (`T-206`):** Fixed SQLAlchemy 2.0 autobegin rollback bug causing `alembic_version` to remain empty on SQLite (`REV: []`) and repeat `upgrade head` to crash with `table app_users already exists`.
3. **`test_stream_engine_unified.py` & `test_stream_engine_verification.py`:** Mocked `TelegramClientManager.get_active_streaming_clients()` / `get_relay_channel_id()` so isolated tests never attempt live MTProto connections.
4. **`test_e2e_streaming_integration.py`:** Passed non-VLC `User-Agent: curl/8.0` for multi-tenant Telethon fallback verification while preserving strict Rust-only VLC enforcement.
5. **`test_sync_v2_adversarial.py`:** Cleared global `peer_registry` scope and passed `session_path=None` so `quarantined_ambiguous_rows == 18` is deterministic and independent of live Telegram sessions.

## 4. Remaining External Blockers & Deferred Items
See [REMAINING-RISKS.md](file:///home/nandha/Desktop/desktop/TG_TOOL/implementation/REMAINING-RISKS.md).
- Overall status: **`PARTIAL_COMPLETION`** strictly because:
  1. 16 Playwright E2E tests require an authenticated `AppUser` on `http://localhost:8088` (not injected into live DB).
  2. Live Telegram + external VLC runtime benchmarks are blocked without authorized live credentials/runtime.
  3. Longer-term architectural items remain intentionally scoped for follow-up (`T-205` remaining primitives, `T-206` Postgres runtime startup trigger, `F-003` broad `except Exception` narrowing, 14 frontend `oxlint` warnings, and untouched external WIP files).
