# TPot.G v17.0.0 — Final Comprehensive Engineering Verdict

- **Repository**: `/home/nandha/Desktop/desktop/TG_TOOL` (`main` @ `e8c872ddf8dc076ed933584c4f2f9d592de0a7d6`)
- **Audit Mode**: Read-only (no application source code modified by this audit)
- **Date**: 2026-12-26
- **Status**: **COMPLETE (except live authorized VLC/Telegram network benchmarks — `BLOCKED_WITH_REASON`, and pending final Gradle `task-118` result below)**
- **Concurrent External Changes Detected (Untouched)**: `backend/app/routes/series_tracker.py`, `backend/app/services/series_tracker.py`, `frontend/src/components/SeriesWatchlistPanel.tsx`, `frontend/src/services/api.ts`, `frontend/src/types/index.ts`, `backend/app/services/show_bot_discovery.py`, `backend/tests/test_show_bot_discovery.py`.

---

## 1. Engineering Maturity Scorecard (Weighted)

| Category | Weight | Score (0-5) | Basis |
| :--- | ---: | ---: | :--- |
| Product completeness | 10 | 3.5 | Rich multi-platform suite; `SnifferView` feed & `Releases` URL persistence broken |
| Architecture & system design | 10 | 3.5 | Strong Rust/Python/React/Android split; desktop Rust drifted behind Android Rust (`tg_core_common` only 128 LOC) |
| Code quality & maintainability | 8 | 3.0 | Zero `TODO`/`console.log`, ruff passes, tsc passes; monolithic files (`CinemaView.tsx` 4,432L) & widespread `except Exception` |
| Functional correctness | 10 | 3.0 | 778/794 backend pytest pass, 19/19 Rust pass; P1 bugs in VLC fallback, Phone external player auth, `QueueManager` worker death |
| Performance & scalability | 7 | 3.0 | Strong singleflight DC auth & dual-lane design; priority-blind `in_flight` coalescing & global `chatSyncStore` re-render storms |
| Security & privacy | 10 | 4.0 | Strong loopback/host/forwarding checks, AES-256-GCM vault, log redaction, `0600` session files; minor route-level auth gaps |
| Reliability & recovery | 8 | 3.0 | Good Android Rust self-healing; desktop Rust lacks runner recovery & `RustBridge` can orphan duplicate daemon |
| Data integrity & storage | 7 | 3.5 | SQLite WAL/FK/busy_timeout + Postgres asyncpg normalization; runtime uses `create_all()` instead of Alembic |
| UI/UX & accessibility | 5 | 3.5 | Cohesive TV Leanback/Compose + D-pad focus discipline; minor a11y gaps & `SnifferView` non-docked feed hidden |
| Testing & validation | 8 | 3.5 | Large automated suite (794 pytest + 20 Rust + Android Gradle + 19 Playwright); 16 pytest failures (8 from `Query(None)` direct calls) |
| Infrastructure & deployment | 3 | 3.5 | 5 CI workflows + Docker + Linux/macOS/Windows packaging; `updater.py` missing dirty-tree guard |
| Documentation & observability | 3 | 3.0 | Good docs; minor drift (`app.version="2.0.0"` vs `17.0.0`, middleware docstring) |
| Cost & sustainability | 2 | 4.5 | Local-first ₹0 architecture with optional Cloudflare telemetry worker |

**Normalized Weighted Score**: **67.6 / 100** (Functional, well-architected **BETA / RELEASE CANDIDATE** for local-first use, with **9 targeted P1 fixes** required before declaring production-proven).

---

## 2. All 9 Verified P1 Findings (High Impact)

| ID | Domain | Location | Issue |
| :--- | :--- | :--- | :--- |
| **F-009** | Android Phone | `MainActivity.kt:95-103` | External player launch omits `X-Core-Token` headers & `?st=` `streamToken` (causes 401 vs TV). |
| **F-010** | Streaming / VLC | `proxy_streaming.py:909-943`, `stream_engine.py:767-990` | Silent Telethon fallback on VLC / media-player path violates Rust-only requirement. |
| **F-011** | Rust Core | `rust_core/src/stream.rs:886-937` | Priority-blind `in_flight` coalescing forces Express seeks to wait behind Bulk RPCs (20s timeout / rate limit). |
| **F-012** | Rust Core | `rust_core/src/main.rs:517-552` | Dropped-runner retry runs outside cancel-generation `tokio::select!` loop. |
| **F-013** | Backend | `queue_manager.py:581` | `_resolve_client_for_item` runs outside `try/except`; `UploadFailedError` kills worker task permanently. |
| **F-014** | Backend | `rust_bridge.py:365-436` | Transient `/health` timeout spawns duplicate orphan `tg-rust-core`; `rust_core.log` is unbounded. |
| **F-015** | Backend | `rust_bridge.py:50-66` | `.rust_core_token` read error silently generates a mismatched in-memory token (401 loop). |
| **F-016** | Frontend | `AppContext.tsx:188, 224-226` | `releases` tab omitted from `VALID_URL_TABS` & `localStorage` restore. |
| **F-017** | Frontend | `SnifferView.tsx:73, 529-715` | Non-docked `SnifferView` hides feed & disconnects `setCategoryFilter`. |

---

## 3. Architecture Verdict & Alternatives

```mermaid
flowchart LR
    UI["Web / Desktop (React 19)"] -->|"HTTP / WS :8088"| API["FastAPI Control Plane"]
    VLC["VLC / External Players"] -->|"HTTP Range :8088"| API
    API -->|"Loopback IPC :8099"| RUST["tg-rust-core (3,604 LOC)"]
    AND["Android Phone & TV (Kotlin)"] -->|"JNI (6/6 verified)"| ANDRUST["android/tg_core_rust (9,825 LOC)"]
    RUST -.->|"Only 128 LOC shared!"| COMMON["tg_core_common"]
    ANDRUST -.->|"Only 128 LOC shared!"| COMMON
```

- **Recommended Verdict**: **KEEP HYBRID ARCHITECTURE & CONSOLIDATE RUST CORE** (incremental modernization, **not** a rewrite).
- **Highest-ROI architectural upgrade (F-024)**: Move shared singleflight `DcAuthState`, generation-tagged `InFlightGuard`, `BoundedLruMap`, `is_runner_dropped_error`, `LaneRecoveryState`, and `EXPRESS_MAX_COOLDOWN_SLEEP` from `android/tg_core_rust/` into `tg_core_common/` so desktop `rust_core/` immediately inherits Android's hardening.

---

## 4. Prioritized Implementation Roadmap

### Phase A — Critical Stabilization (P1 Fixes)
1. Enforce fail-closed Rust-only path for VLC / media players (**F-010**).
2. Add lane/priority awareness to `in_flight` coalescing + move dropped-runner retry inside `tokio::select!` (**F-011, F-012**).
3. Pass `headers` + `?st=` `streamToken` in Phone `MainActivity.launchExternalVlc` (**F-009**).
4. Move `_resolve_client_for_item` inside `try/except` in `QueueManager._worker_loop` (**F-013**).
5. Fix `RustBridge.start_daemon` duplicate spawn, log rotation, and `.rust_core_token` error handling (**F-014, F-015**).
6. Add `'releases'` to `VALID_URL_TABS`/restore (**F-016**); restore/remove hidden `SnifferView` feed (**F-017**).

### Phase B — Correctness, Security & Test Hygiene (P2)
- Restore `git status --porcelain` guard in `updater.py:_install_source_git()` (**F-018**).
- Normalize `account_id = account_id if isinstance(account_id, str) else None` in `chats.py` (**F-008**, fixes 8/16 pytest failures).
- Elevate `POST /api/settings/concurrency` to `verify_admin_auth` (**F-021**) & add `Depends(verify_auth)` on 3 thumbnail/preview routes (**F-022**).
- Await cancelled tasks in `turbo_pool.py:499-504` (**F-020**) & consolidate `_GlobalTurboRateCap` with `rate_governor` (**F-027**).
- Fix `tpot.g_DATA_DIR` env var (**F-001**), run `cargo fmt` on `stream.rs` (**F-002**), recreate `venv/` (**F-006**), wire Alembic migrations (**F-023**).

### Phase C — Consolidation & Performance (P2/P3)
- Consolidate Android Rust reliability primitives into `tg_core_common` (**F-024**).
- Split `chatSyncStore.ts` subscriptions by thread + FIFO `seenEventIds` (**F-026**); soften backend probe lockout (**F-025**).
- Resolve `MpvNovaPlayerActivity.launchExternalPlayer` result/service cleanup (**F-019**).
- Clear 16–17 `oxlint` warnings (**F-005**), remove orphaned TV screens (`TvChatsScreen`, `TvDashboardScreen`, `TvChatsContent`, `TvDashboardContent` — **F-007**), and incrementally narrow `except Exception` handlers (**F-003**).

---

## 5. Final Verdict Classification
- **Local-First Desktop / Web**: **BETA / RELEASE CANDIDATE** (pending Phase A fixes).
- **Android TV**: **RELEASE CANDIDATE** (clean D-pad/focus architecture & 6/6 JNI contract).
- **Android Phone**: **BETA** (blocked by **F-009** external player auth omission).
- **Public Multi-Tenant Production**: **NOT READY** (requires Phase A + Alembic migrations + live load/seek benchmarks).
