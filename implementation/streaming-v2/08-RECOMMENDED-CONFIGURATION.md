# 08 — Recommended Production Configuration

Based on combined evidence from `implementation/streaming-optimization/ab-live-results.json` and `implementation/streaming-v2/raw-results.json`:

| Setting | Value | Rationale | Rollback |
| --- | :---: | --- | --- |
| `TPOTG_ADAPTIVE_STREAMING` | **`1`** | Enables bounded single-account high-RTT feedback controller (`fb_single_cap` 4–8) after `next_to_deliver >= 4` without hurting cold `chunk 0` latency | `0` |
| `TPOTG_ADAPTIVE_TIMEOUT` | **`1`** | Keeps Python timeout strictly above Rust EWMA-scaled Express budget (`12–22s` head / `16–24s` media player), preventing premature `8.0s` aborts during `10–18.5s` `DC=4` RTT spikes | `0` |
| Active accounts | `1` | Single-account invariant preserved | N/A |
| VLC transport | Rust-only | Fail-closed (`RustOnlyPlaybackError`); zero silent Telethon fallback | N/A |
| `FLOOD_WAIT` | Strict | Zero violations across all runs | N/A |
| Restart pacing (ops) | `>=5s` pause or `TimeoutStopSec` bump | Avoids Telethon SQLite `database is locked` overlap seen during rapid back-to-back benchmark restarts | N/A |

## What Was Deliberately NOT Changed
- No hardcoded DC IDs, show names, or MKV byte offsets.
- No speculative bypass of `Range=bytes=0-` behavior without full RFC 9110 compatibility verification.
- No increase of single-account `in_flight` above bounded `fb_single_cap` (`4–8`) due to high cancellation rates (`52–68%`) during cold MKV opens.
