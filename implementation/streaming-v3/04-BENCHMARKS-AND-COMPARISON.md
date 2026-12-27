# 04 — Streaming V3 Benchmarks & V2 Comparison

## V2 Post-Patch Measured Baseline (`task-968`, `active_accounts: 1`)
| Metric | `cmc_v2_postpatch` (`DC=4`) | `control_v2_postpatch` (`DC=5`) |
| --- | ---: | ---: |
| `libVLC` cold timeline advance | `10,809.92 ms` (down from `16,548.63 ms`) | `3,065.04 ms` |
| `chunks_requested` / `cache_misses` | `16 / 16` | `28 / 28` |
| `chunks_cancelled` | `6` (down from `13–16`) | `17` |
| `timeouts` / `flood_waits` / `slow_requests` | `0 / 0 / 0` | `0 / 0 / 0` |
| Warm head TTFB median | `13.08 ms` | `11.04 ms` |
| Forward / Backward / Rapid seek medians | `6.54 / 7.65 / 13.08 ms` | `10.56 / 7.87 / 11.07 ms` |

## Expected Benefit of `confidence=medium` Predictive Pre-Auth (To Be Measured Live)
- Cold `DC=4` authorization measured **`3,561–5,282 ms`** in V2 critical-path traces.
- Calling `POST /api/media/prewarm/{chat_id}/{message_id}?confidence=medium` while the user opens movie details moves that `3.5–5.3s` handshake **off the Play click critical path** with **0 media bytes downloaded**.
- Live cold-vs-preauthed A/B measurement should be run directly after restarting `tg-power-suite.service` and `tg-rust-core.service`.
