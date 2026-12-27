# Independent Audit Validation Report (`TPot.G v17.0.0`)

- **Date**: 2026-12-26
- **Commit**: `e8c872ddf8dc076ed933584c4f2f9d592de0a7d6` (`main`)
- **Mode**: Independent read-only line-by-line verification

## 1. P1 Findings Re-Verification Matrix

| ID | Original Sev | Independent Verdict | Evidence | Exact Line(s) Verified |
| :--- | :---: | :---: | :---: | :--- |
| **F-009** | P1 | **CONFIRMED** | E2 | `android/app/src/main/java/com/tgpowersuite/app/MainActivity.kt:99-107` — `launchExternalVlc` calls `ExternalPlayerLauncher.launchForResult` without `headers` or `streamToken`. |
| **F-010** | P1 | **CONFIRMED** | E2 | `backend/app/routes/proxy_streaming.py:895-930` & `stream_engine.py:767-990` — silent fallback to Telethon `GetFileRequest` on Rust error/timeout with no VLC/media-player fail-closed gate. |
| **F-011** | P1 | **CONFIRMED** | E2 | `rust_core/src/stream.rs:897` — `let sf_key: InFlightKey = (key.clone(), None);` coalesces High/Express seeks with Bulk RPCs unconditionally. |
| **F-012** | P1 | **CONFIRMED** | E2 | `rust_core/src/main.rs:519-550` — dropped-runner retry `.await` runs outside the `tokio::select!` cancel-notify loop. |
| **F-013** | P1 | **CONFIRMED** | E2 | `backend/app/services/queue_manager.py:581` — `await self._resolve_client_for_item(...)` runs outside the `try:` block starting at line 592. |
| **F-014** | P1 | **CONFIRMED** | E2 | `backend/app/services/rust_bridge.py:365-402` — `/health` timeout (1.5s) spawns duplicate `subprocess.Popen` without checking `self._process.poll() is None`; `rust_core.log` opens in append mode with no rotation. |
| **F-015** | P1 | **CONFIRMED** | E2 | `backend/app/services/rust_bridge.py:50-65` — `except Exception: pass` on `token_file.read_text()` silently generates and overwrites a new random token. |
| **F-016** | P1 | **CONFIRMED** | E2 | `frontend/src/context/AppContext.tsx:188,224-226` — `'releases'` missing from `VALID_URL_TABS` and `localStorage` restore. |
| **F-017** | P1 | **CONFIRMED** | E2 | `frontend/src/views/SnifferView.tsx:73,529-715` — non-docked mode hides feed & `setCategoryFilter` has no callers. |

## 2. False Positives / Revisions Check
- **F-004 (Rust `.unwrap()` risk)**: Already properly **downgraded to P3** — all runtime unwraps outside `main()` startup are inside `#[cfg(test)]`.
- **F-006 (`venv/bin/pytest` stale shebang)**: Confirmed **local-env only** — zero stale `/home/nandha/Desktop/TG_TOOL` paths in tracked source files.
- **F-008 (`403 forbidden_unowned_account` on 8 tests)**: Confirmed **not a production HTTP auth bypass** — direct-call `Query(None)` normalization gap in `chats.py`.
- **Zero unverified claims** promoted as passing; live VLC/Telegram benchmarks remain explicitly `BLOCKED_WITH_REASON`.
