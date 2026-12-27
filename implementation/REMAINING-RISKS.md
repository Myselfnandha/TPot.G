# Remaining Risks & External Blockers

1. **Blocked Live Benchmarks**: Cold/warm/resume live VLC playback, +600s/-120s seek latencies, and saturated multi-account interference require a live authorized Telegram session & external VLC runtime.
2. **16 Live-Auth Playwright E2E Tests**: Playwright Chromium v1234 is now installed, and `test_sync_v2_playwright.py` (3/3 self-contained tests) **PASSED** in `37.99s`. The remaining 16 tests (`test_challenger_m1_empirical.py`, `test_challenger2_m1_adversarial.py`, `test_challenger2_m1_deep.py`, `test_voice_session_ui.py`) expect an authenticated `AppUser` in the database served by `http://localhost:8088`; they skip cleanly under the isolated empty pytest DB so we do not inject test sessions into the live user database.
3. **External Concurrent WIP (Left Untouched)**: `series_tracker.py`, `SeriesWatchlistPanel.tsx`, `api.ts`, `types/index.ts`, `show_bot_discovery.py`, `test_show_bot_discovery.py` (contains 3 WIP pytest failures & 2 `F401` ruff warnings).
4. **Deferred Architectural Follow-Ups**:
   - Full `tg_core_common` extraction of `DcAuthState`, `InFlightGuard`, and `LaneRecoveryState` (`T-205` — `EXPRESS_MAX_COOLDOWN_SLEEP`, `is_runner_dropped_error`, and `BoundedLruMap` are extracted).
   - Runtime Alembic startup trigger for Postgres/production (`T-206` — `backend/alembic/env.py` SQLAlchemy 2.0 commit bug fixed and verified on fresh SQLite, repeat SQLite, pre-existing `create_all` SQLite stamp, and offline Postgres SQL generation).
   - Per-thread `chatSyncStore.ts` subscriptions & monolithic view decomposition (`CinemaView.tsx`, `SeriesWatchlistPanel.tsx`, `VideoPlayerModal.tsx`).
   - Remaining 14 `oxlint` warnings in frontend (`0` errors; mostly `react/preserve-manual-memoization` in `CinemaView.tsx` and `react/set-state-in-effect` in `ReleasesView.tsx`).
   - Narrowing remaining broad `except Exception` handlers in `backend/app/` (`F-003`).
   - `TvDashboardContent` is actively imported by `android/tv-preview/src/main/kotlin/com/tgpowersuite/tv/preview/TvPreviewMain.kt:55`, so orphaned TV screen cleanup (`F-007`) must retain it until preview references are updated.
5. **Android Lint Suppressions Verified**:
   - `TvMainActivity.kt:89` `@SuppressLint("RestrictedApi")`: Narrowly scoped to `dispatchKeyEvent` for `onBackPressedDispatcher.hasEnabledCallbacks()` (no public API getter; fixes Compose 1.7 TV D-pad Back swallowing).
   - `TvPlayerScreen.kt:1` `@file:OptIn(UnstableApi::class)`: Scoped to single Media3 player file (required by Media3 1.x `@UnstableApi` APIs).
