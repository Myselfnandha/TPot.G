# 01 — Current Streaming Architecture

## Overview
TPot.G uses a **Rust-only MTProto data plane** (`tg-rust-core` on `127.0.0.1:8099`) paired with a **Python FastAPI control & HTTP Range plane** (`tg-power-suite` on `127.0.0.1:8088`) for external VLC and media-player playback.

## Data Path (Single Account)
1. **Client (`VLC / libVLC`)** sends HTTP `Range` requests to `/dl/{chat_id}/{message_id}/{filename}`.
2. **Proxy layer (`backend/app/routes/proxy_streaming.py`)** validates auth/tenant scope and delegates to `StreamEngine.stream_media()`.
3. **Python `StreamEngine` (`backend/app/services/stream_engine.py`)**:
   - Checks 2-tier RAM cache (`stream_buffer` + `stream_cache_service`).
   - Enforces **Rust-only VLC playback**: raises `RustOnlyPlaybackError` immediately if Rust is unavailable/prohibited (no silent Telethon fallback).
   - Uses `rust_bridge.wait_until_ready(timeout_s=5.0, cancel_event=stop_event)` for bounded, cancellation-aware startup readiness.
   - Runs `pipelined_chunk_producer()` with per-DC EWMA latency tracking (`_dc_latency_ewma`) and adaptive high-latency concurrency.
4. **Python `RustBridge` (`backend/app/services/rust_bridge.py`)**:
   - Persistent `httpx.AsyncClient` reused across health and chunk RPCs.
   - Separates process liveness (`process_healthy`) from streaming readiness (`ready` / `active_accounts > 0`).
   - Invalidates stale negative health cache immediately upon successful `register_session()`.
   - Coordinates singleflight registration via `_register_task`.
5. **Rust Core (`rust_core/src/`)**:
   - **Dual-lane `grammers` clients** per account: Express (interactive startup/seeks) and Bulk (background/read-ahead).
   - **`AntiBanPacer` (`safety.rs`)**: Token-bucket AIMD pacing + strict Telegram `FLOOD_WAIT` compliance (`Err(remaining_secs)` on Express when remaining > 2s; full sleep on Bulk).
   - **`StreamEngine` (`stream.rs`)**:
     - `ChunkRingCache` (512 KiB page-aligned LRU with hit/miss/byte counters).
     - Lane-tagged singleflight deduplication (`InFlightKey = (ChunkKey, Option<lane_tag>)`).
     - Per-DC auth singleflight (`DcAuthState`) with single-DC eviction (`clear_authed_dc`).
     - Per-DC metrics (`DcMetricsSnapshot`: requests, completed, errors, timeouts, flood_waits, cache_hits, cache_misses, bytes_delivered, slow_requests, EWMA/min/max RTT).
     - Adaptive RPC timeout budgets (`TPOTG_ADAPTIVE_TIMEOUT`, default enabled).
     - Latest-seek-wins session generation cancellation (HTTP `409`).

## Constraints Preserved
- Single Telegram account only (no account pooling added).
- Zero silent Telethon fallback for VLC playback.
- Full Telegram `FLOOD_WAIT` deadline compliance.
- Tenant isolation and bearer/stream-token authentication preserved.
