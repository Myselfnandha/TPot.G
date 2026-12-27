# TPot.G v17.0.0 — Dependency-Aware Implementation Master Plan

> **Execution Constraint**: No application code was modified during this audit. Execute tasks strictly in priority order with regression tests after each step.

## P0 — Critical Correctness & Data Safety
*(No confirmed P0 data-loss / credential-exposure defects found in static or executed checks.)*

## P1 — Streaming, Worker Reliability, Auth Consistency & Broken Workflows
| Task | Findings | Affected Files & Functions | Solution | Verification |
| :--- | :--- | :--- | :--- | :--- |
| **T-101** | F-010 | `backend/app/routes/proxy_streaming.py:895-930`, `stream_engine.py:767-990` | Enforce fail-closed Rust-only path when `is_media_player` (VLC) is true; return 503 instead of silent Telethon fallback. | Stop `tg-rust-core` → assert VLC `GET /dl/...` returns 503 and `python_fallback_chunks == 0`. |
| **T-102** | F-011 | `rust_core/src/stream.rs:886-937` | Include lane/priority in `InFlightKey` or allow Express seek to race/cancel Bulk in-flight entry. | Rust unit test: Bulk + Express same offset → Express completes without Bulk wait. |
| **T-103** | F-012 | `rust_core/src/main.rs:519-550` | Wrap dropped-runner retry inside the same `tokio::select!` cancel-notify loop. | Rust unit test: cancel arriving during retry returns 409. |
| **T-104** | F-009 | `android/app/src/main/java/com/tgpowersuite/app/MainActivity.kt:95-107` | Mirror `TvMainActivity.launchExternalVlc`: attach `StreamAuthHeaders` and mint `?st=` `streamToken`. | Phone unit test + external player launch verification. |
| **T-105** | F-013 | `backend/app/services/queue_manager.py:581` | Move `await self._resolve_client_for_item(...)` inside the `try/except` block (line 592). | Unit test: `UploadFailedError` marks item `FAILED` and keeps worker alive. |
| **T-106** | F-014, F-015 | `backend/app/services/rust_bridge.py:50-66, 365-436` | Check `self._process.poll() is None` before spawning; rotate `rust_core.log`; only generate token on `FileNotFoundError`. | Unit tests for transient health timeout & unreadable token file. |
| **T-107** | F-016 | `frontend/src/context/AppContext.tsx:188, 224-226` | Add `'releases'` to `VALID_URL_TABS` and `localStorage` restoration. | Refresh on `?tab=releases` stays on Releases. |
| **T-108** | F-017 | `frontend/src/views/SnifferView.tsx:73, 529-715` | Render `filteredFeed`/`search`/`categoryFilter` in non-docked mode or remove dead chip filter UI. | Clicking channel chip filters visible items. |

## P2 — Architecture Consolidation, Auth Hygiene, DB & Tests
| Task | Findings | Solution | Verification |
| :--- | :--- | :--- | :--- |
| **T-201** | F-018 | Restore `git status --porcelain` dirty-tree guard in `updater.py:_install_source_git()`. | `pytest backend/tests/test_updater.py` |
| **T-202** | F-008 | Normalize `account_id = account_id if isinstance(account_id, str) else None` in `chats.py` (3 routes). | Fixes 8/16 pytest failures. |
| **T-203** | F-021, F-022 | Upgrade `POST /api/settings/concurrency` to `verify_admin_auth`; add `Depends(verify_auth)` on 3 `proxy_thumbnails.py` routes. | Auth regression tests. |
| **T-204** | F-020, F-027 | `await asyncio.gather(*in_flight.values(), return_exceptions=True)` in `turbo_pool.py:499-504`; unify `_GlobalTurboRateCap` with `rate_governor`. | Concurrency unit tests. |
| **T-205** | F-024 | Extract `BoundedLruMap`, `DcAuthState`, `InFlightGuard`, `LaneRecoveryState`, `EXPRESS_MAX_COOLDOWN_SLEEP` into `tg_core_common`. | `cargo test --workspace` + Android JNI check. |
| **T-206** | F-023 | Wire Alembic upgrade runner for production/Postgres startups instead of relying solely on `create_all()`. | Migration test on disposable DB. |
| **T-207** | F-001, F-002, F-006 | Rename `tpot.g_DATA_DIR` → `TPOTG_DATA_DIR` (with fallback); run `cargo fmt`; recreate `venv/`. | `cargo fmt --check`, `./venv/bin/pytest`. |

## P3 — UX, Dead Code & Maintainability
- **T-301 (F-025, F-026)**: Add hysteresis to `probeBackend` (2-3 consecutive failures before lockout); scope `chatSyncStore` subscriptions per thread; FIFO eviction for `seenEventIds`.
- **T-302 (F-019)**: Add `streamToken` + `ActivityResultLauncher` cleanup in `MpvNovaPlayerActivity.launchExternalPlayer()`.
- **T-303 (F-005, F-007, F-028)**: Clear 16-17 `oxlint` warnings; remove/archive orphaned TV screens (`TvChatsScreen`, `TvDashboardScreen`, `TvChatsContent`, `TvDashboardContent`); align `bump_version.py` contract with tests.
- **T-304 (F-003)**: Incrementally narrow `except Exception` handlers in `chats.py`, `proxy_streaming.py`, `main.py`, and `rust_bridge.py`.

## P4 — Live Verification & Advanced Enhancements
- Run live VLC cold/warm/resume/+600s/-120s seek & saturated multi-account benchmarks once authorized session is available.
- Run the 19 deselected Playwright E2E tests against live frontend (`:8088`).
- Split monolithic views (`CinemaView.tsx` 4,432L, `SeriesWatchlistPanel.tsx` 2,579L, `VideoPlayerModal.tsx` 2,402L).
