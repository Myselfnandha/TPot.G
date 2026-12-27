# 09 — Final Architecture

## Desktop / Backend (`TPot.G`)
```
VLC / Client
  -> HTTP Range /dl/{chat_id}/{msg_id}/{filename}
  -> backend/app/routes/proxy_streaming.py (auth & tenant scope)
  -> backend/app/services/stream_engine.py
       - 2-tier RAM cache (stream_buffer + stream_cache_service)
       - Rust-only VLC enforcement (RustOnlyPlaybackError)
       - _dc_latency_ewma[(dc_id, id(client))]
       - Bounded hysteresis feedback controller (fb_single_cap 4..8 after next_to_deliver >= 4)
       - Fixed _prefetch_dual_anchors() (exact final EOF chunk; head guarded for multi-account)
       - t_dc_auth_ms critical-path logging
  -> backend/app/services/rust_bridge.py
       - Persistent httpx.AsyncClient
       - process_healthy vs ready separation + negative-cache invalidation
       - Singleflight wait_until_ready(timeout_s=5.0, cancel_event)
  -> rust_core (127.0.0.1:8099, single Telegram account)
       - Dual-lane grammers clients (Express / Bulk)
       - Strict FLOOD_WAIT compliance (Express fail-fast >2s)
       - Single-DC AUTH_KEY_UNREGISTERED eviction (clear_authed_dc)
       - Lane-tagged singleflight deduplication
       - ChunkRingCache (512 KiB pages, exact 1:1 hit/miss counters)
       - Per-DC metrics & adaptive RPC timeouts (TPOTG_ADAPTIVE_TIMEOUT=1)
       - Latest-seek-wins generation cancellation (HTTP 409)
```

## Android TV
- Shared `AudioTrackPrefs.kt` (`tv_ui_prefs`, 200-entry LRU) across **old** (`TvPlayerScreen.kt`, `ExoPlayerEngine.kt`, `LibMpvEngine.kt`) and **new** (`MpvNovaPlayerActivity.kt`).
- `android/tg_core_rust` local MTProto HTTP proxy: backgrounded disk writes, pinned head/tail index pages (`MAX_PINNED_PAGES = 4`), 4-page lookahead with `in_flight` dedup, and `is_small_probe` lookahead skip.
