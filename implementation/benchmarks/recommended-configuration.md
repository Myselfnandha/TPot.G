# Recommended Single-Account Streaming Configuration

## Verified Defaults
- **Transport:** Rust-only for VLC/media-player requests (`RustOnlyPlaybackError` fail-closed; zero silent Telethon fallback).
- **`FLOOD_WAIT` Handling:** Express lane returns `Err("FLOOD_WAIT_<n>: Account cooling down")` immediately when remaining cooldown exceeds `2s` (no premature RPCs). Bulk lane sleeps the full server-imposed cooldown.
- **DC Auth Caching:** Per-`(tenant_id, account_idx, dc_id)` eviction on `AUTH_KEY_UNREGISTERED` (`clear_authed_dc`), preserving healthy DCs.
- **Singleflight Dedup:** Lane-tagged `InFlightKey` (`Some(1)` Express vs `Some(0)` Bulk) so urgent seeks never inherit Bulk timeouts.
- **Chunk Size:** `512 KiB` (safely under `grammers-mtproto` 1 MiB `MessageContainer` limit).
- **Safe Rollback:** Previous release binary can be restored via `git checkout` of `rust_core/src/safety.rs` & `stream.rs` and `cargo build --release --locked && systemctl --user restart tg-rust-core.service`.
