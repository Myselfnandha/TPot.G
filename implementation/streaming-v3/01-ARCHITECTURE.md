# 01 — TPot.G Streaming V3 Architecture

## Core Design: Confidence-Tiered Predictive Playback Preparation + Authorized DC Reuse
Preserves every verified V2 improvement (single account, Rust-only VLC, strict `FLOOD_WAIT`, latest-seek-wins, adaptive timeouts `1/1`, bounded hysteresis feedback controller `fb_single_cap` 4–8, exact `1:1` cache miss counters, exact final EOF/Cues tail prefetch, single-account head-anchor dedup guard, and `auth=...ms` instrumentation).

### Confidence-Based Preparation (`/api/media/prewarm/{chat_id}/{message_id}?confidence=...`)
Implemented in [proxy_streaming.py](file:///home/nandha/Desktop/desktop/TG_TOOL/backend/app/routes/proxy_streaming.py):

| Confidence Tier | Trigger Example | Action | Media Bytes Downloaded |
| --- | --- | --- | ---: |
| `low` | Browsing list / initial focus | Local metadata resolution only | `0 B` |
| `medium` | Opening movie details / episode selected | Verify Rust readiness + singleflight `ensure_dc_authed(dc_id)` on the single account | **`0 B`** |
| `high` | Explicit resume / Play intent / approaching episode end | DC pre-auth + bounded head & exact tail Cues prewarm | Bounded (`<=1 MiB`) |

### Authorized Foreign-DC Connection Reuse (Already Active in `rust_core`)
- `rust_core/src/stream.rs`: singleflight `DcAuthState` prevents duplicate `ExportAuthorization` / `ImportAuthorization` handshakes.
- Scoped invalidation: `clear_authed_dc(tenant_id, account_idx, dc_id)` evicts only the affected DC on `AUTH_KEY_UNREGISTERED`, keeping healthy DC authorizations warm.
- No raw authorization material persisted insecurely; no additional Telegram accounts created; no Telegram cooldown bypassed.

### Test Isolation Guard
- `backend/tests/conftest.py` enforces fail-fast isolation against live `backend/data`, `backend/sessions`, port `8099`, and the live Rust core token before test collection.
