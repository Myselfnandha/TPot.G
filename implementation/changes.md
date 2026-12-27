# TPot.G Implementation Changes Log

- **T-101 (F-010 — Rust-only VLC probe):** `backend/app/routes/proxy_streaming.py` — fails closed with HTTP `503` instead of silently falling back to Telethon `GetFileRequest` when `is_media_player` is true on bounded probes.
- **T-102 (F-011 — Lane-aware singleflight coalescing):** `rust_core/src/stream.rs` — tags `InFlightKey` with `Some(1)` for `StreamPriority::High` (Express) vs `Some(0)` for Bulk so urgent seeks never wait behind Bulk RPCs.
- **T-103 (F-012 — Cancel-aware dropped-runner retry):** `rust_core/src/main.rs` — wraps dropped-runner retry inside the `tokio::select!` cancel-notify loop so a newer seek cancels an in-flight retry with HTTP `409`.
- **T-104 (F-009 — Android Phone external VLC auth):** `android/app/src/main/java/com/tgpowersuite/app/MainActivity.kt` — attaches `StreamAuthHeaders` and minted `?st=` `streamToken` matching `TvMainActivity.launchExternalVlc`.
- **T-105 (F-013 — `QueueManager` worker survival):** `backend/app/services/queue_manager.py` — moves `await self._resolve_client_for_item(...)` inside the `try/except` block so `UploadFailedError` marks the item `FAILED` instead of killing the worker coroutine.
- **T-106 (F-014, F-015 — `RustBridge` hardening):** `backend/app/services/rust_bridge.py` — refuses duplicate daemon spawn when `self._process.poll() is None`, rotates `rust_core.log` above 10 MB, and raises on unreadable `.rust_core_token` instead of silently rotating.
- **T-107 (F-016 — Releases tab persistence):** `frontend/src/context/AppContext.tsx` — adds `'releases'` to `VALID_URL_TABS` and `localStorage` restoration.
- **T-201 (F-018 — Updater dirty-tree guard):** `backend/app/services/updater.py` — restores `git status --porcelain` check before `git pull --ff-only`.
- **T-202 (F-008 — Direct-call `Query(None)` normalization):** `backend/app/routes/chats.py` — normalizes `account_id = account_id if isinstance(account_id, str) else None` in `list_chat_topics`, `get_chat_messages`, and `reconcile_chat_state`.
- **T-203 (F-021, F-022 — Auth consistency):** `backend/app/routes/upload.py` (`POST /api/settings/concurrency` → `verify_admin_auth`), `backend/app/routes/proxy_thumbnails.py` (adds explicit `Depends(verify_auth)` on 3 routes).
- **T-204 (F-020 — TurboPool cancellation cleanup):** `backend/app/telegram/turbo_pool.py` — awaits cancelled `in_flight` tasks with `asyncio.gather(..., return_exceptions=True)`.
- **T-207 (F-001, F-002 — Env var & rustfmt):** `backend/app/config.py` (`TPOTG_DATA_DIR` with `tpot.g_DATA_DIR` fallback); ran `cargo fmt` on `rust_core/`.

## Verification Summary
- `rust_core`: `cargo fmt --check && cargo test --locked --quiet` → **PASS** (`19 passed, 0 failed`)
- `frontend`: `tsc -b --noEmit && npm run lint` → **PASS** (`0 errors, 17 warnings`)
- `pytest` (targeted fixed suites): `test_chat_avatar_and_topics.py`, `test_chats_reconcile_guard.py`, `test_updater.py` → **PASS** (`58 passed in 4.66s` — fixes 10/16 prior failures)
- `backend-ruff`: **0 errors** in all modified files (2 pre-existing `F401` unused imports in untouched external WIP files `series_tracker.py` & `show_bot_discovery.py`)
