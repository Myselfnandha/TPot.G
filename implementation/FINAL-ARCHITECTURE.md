# TPot.G Final Architecture & Shared Rust (`T-205`) Decisions

## 1. Shared Rust Core (`tg_core_common`) Candidate Decisions

| Candidate | Decision | Evidence & Justification |
| --- | --- | --- |
| `TokenBucket` & `extract_flood_wait_secs` | **EXTRACT_AND_VERIFY** | Already shared in `tg_core_common/src/lib.rs`, used by both `rust_core` and `android/tg_core_rust`. Verified via unit tests + Clippy `-D warnings`. |
| `EXPRESS_MAX_COOLDOWN_SLEEP` | **EXTRACT_AND_VERIFY** | Extracted to `tg_core_common/src/lib.rs` (`2s`). Re-exported in `android/tg_core_rust/src/safety.rs` and used by desktop `rust_core`. |
| `is_runner_dropped_error` | **EXTRACT_AND_VERIFY** | Extracted to `tg_core_common/src/lib.rs` as case-insensitive union of desktop & Android runner-drop patterns. Reused by both crates. |
| `BoundedLruMap<K, V>` | **EXTRACT_AND_VERIFY** | Extracted to `tg_core_common/src/lib.rs` with `get`, `get_cloned`, `evict_one_matching`, `len`, `is_empty`, `is_full`. Duplicate private definition removed from `android/tg_core_rust/src/stream.rs` (`-64` lines). |
| `DcAuthState` | **KEEP_PLATFORM_SPECIFIC** | Desktop `rust_core` tracks multi-tenant `(tenant_id, account_idx, dc_id)` auth states with HTTP daemon reload semantics; Android `tg_core_rust` holds a single-user `watch::Receiver<Option<Result<(), String>>>` enum bound to JNI lifecycle. |
| `InFlightGuard` | **KEEP_PLATFORM_SPECIFIC** | Desktop `main.rs` holds `InFlightGuard<'a>` tied to Axum request cancellation tokens and `AppState` telemetry; Android `stream.rs` holds an owned RAII counter bound to JNI/ExoPlayer stream slots. |
| `LaneRecoveryState` | **KEEP_PLATFORM_SPECIFIC** | Only exists in `android/tg_core_rust/src/session.rs` for mobile network handoffs (Wi-Fi/cellular). Desktop uses `connection_recovery.py` + daemon cooldown maps. |
| Retry / Cancellation Policies | **KEEP_PLATFORM_SPECIFIC** | Desktop Axum returns HTTP `409 Conflict` on superseded generation via `tokio::select!`; Android JNI propagates cancellation via `watch::Sender<u64>` directly to ExoPlayer data source reads. |
| Cache Layer (`RamRingCache` / `DiskLruCache`) | **KEEP_PLATFORM_SPECIFIC** | Desktop coordinates with Python `stream_buffer` + `stream_cache` across IPC; Android owns local app-private flash storage and `TvTempCacheCleaner`. |

## 2. Database Migration Architecture (`T-206`)
- `backend/alembic/env.py`:
  - Uses PostgreSQL `pg_advisory_lock(894723894723)` / `pg_advisory_unlock` for concurrent deploy safety.
  - Fixed SQLAlchemy 2.0 autobegin rollback bug (`connection.commit()` after `context.begin_transaction()`).
  - Fixed `context.stamp()` `AttributeError` (`context.get_context().stamp(ScriptDirectory.from_config(config), "ae9b4dcc8a72")`).
  - Verified live on **both SQLite AND real PostgreSQL 16** (fresh, repeat, concurrent 2-process upgrade, pre-existing `create_all` auto-stamp, and data preservation).

## 3. Fail-Closed Rust-Only VLC Contract (`T-101`)
- `backend/app/routes/proxy_streaming.py:920` and `backend/app/services/stream_engine.py` both fail closed unconditionally for `is_media_player=True` (including when `rust_allowed=False`).
- `RustOnlyPlaybackError(RuntimeError)` immediately terminates `pipelined_chunk_producer()` with zero retry loops and zero silent Telethon fallback.
- Non-VLC downloads (`is_media_player=False`) retain existing multi-tenant Telethon fallback behavior.
