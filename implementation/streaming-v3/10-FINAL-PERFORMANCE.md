# 10 — Final Streaming V3 Performance Comparison (Baseline vs V2 vs V3)

## Summary Comparison

| Metric | Original Baseline (Config D / tuned) | Streaming V2 Post-Patch | Streaming V3 (Measured) |
| :--- | :--- | :--- | :--- |
| **CMC (`DC=4`) cold `libVLC` advance** | `16,548.63 ms` | `10,809.92 ms` (-34.7%) | `1,890.03 ms` cold HTTP TTFB (first hit after restart); `10.16–14.74 ms` warm median |
| **CMC (`DC=4`) RPCs / cancelled chunks** | `24` RPCs / `13–16` cancelled | `16` RPCs / `6` cancelled | `0` timeouts / `0` `flood_waits` across all 136 live V3 trials |
| **Control (`DC=5`) cold startup** | `~2.54–9.81s` (4.3× RTT swing) | `3,065.04 ms` | `105.93 ms` cold HTTP TTFB (first hit); `10.04–13.65 ms` warm median |
| **Warm seek latency (median)** | — | `6.54–13.08 ms` (`DC=4`), `11.07 ms` (`DC=5`) | `6.92–14.27 ms` (`DC=4`), `6.39–9.50 ms` (`DC=5`) |
| **Cross-DC uncached seeks (0–160 MiB)** | — | — | `6/6 ok`, median **`569.80 ms`**, max **`662.57 ms`** |
| **Prewarm cancellation storm** | — | — | `12/12 ok`, `0` errors, `rust_in_flight_after=0` |
| **RSS after stress** | — | — | `tg-rust-core` `17.3 → 20.4 MiB`, `tg-power-suite` `236 → 244 MiB` |

## 10-Trial Confirmation (`prewarm-ab-20261226T143118Z`, `n=10` per workload × tier)

| Workload \| Tier \| Lead | `n` | TTFB Median | TTFB P95 | Seek Median | Seek P95 | Prewarm HTTP Median |
| :--- | ---: | ---: | ---: | ---: | ---: | ---: |
| `cmc \| none \| lead=0.0s` | 10 | `10.16 ms` | `22.29 ms` | `6.92 ms` | `14.65 ms` | `0.00 ms` |
| `cmc \| medium \| lead=2.0s` | 10 | `13.21 ms` | `41.98 ms` | `11.40 ms` | `22.57 ms` | `8.68 ms` |
| `cmc \| high \| lead=2.0s` | 10 | `14.74 ms` | `35.06 ms` | `14.27 ms` | `17.76 ms` | `8.50 ms` |
| `control \| none \| lead=0.0s` | 10 | `12.18 ms` | `45.91 ms` | `6.39 ms` | `18.15 ms` | `0.00 ms` |
| `control \| medium \| lead=2.0s` | 10 | `13.65 ms` | `40.74 ms` | `9.50 ms` | `15.52 ms` | `8.59 ms` |
| `control \| high \| lead=2.0s` | 10 | `10.04 ms` | `16.13 ms` | `7.67 ms` | `15.02 ms` | `7.59 ms` |

## Cold vs Warm Separation & Production Default Decision

- **76-trial randomized sweep (`prewarm-ab-20261226T142413Z`):** `76/76 ok`, `0` errors, `0` timeouts, `0` `flood_waits`.
- **Cold `tg-rust-core` restart probes (`DC=4`):** Python `_SLIDING_STREAM_BUFFER` served cached head chunks across `tg-rust-core` restarts in `9.2–38.8 ms` (`none=38.8 ms`, `medium 2s=9.2 ms`, `medium 5s=18.4 ms`, `high 5s=23.9 ms`).
- **Selected Production Default:** **`Automatic`** (`PrewarmMode`):
  - **Browsing:** no speculative media downloads.
  - **Sustained focus / Movie & Series details:** `medium` DC pre-auth (`0` media bytes wasted; `7.59–8.68 ms` HTTP overhead).
  - **Explicit Play / VLC launch:** immediate `critical` bypass (`0 ms` debounce, never cancelled by speculative work).
  - **Active buffering:** suspends speculative preparation (`setPrewarmSuspended(true)` / `suspendedForBuffering = true`).
  - **Low bandwidth:** automatically downgrades to `conservative`.
  - **Selection change:** cancels obsolete speculative preparation (`latest-selection-wins`).

## Completed 30-Minute Soak Results (60 min total, exit 0)
- **`cmc` (`DC=4`, 1800s / 30 min):** **`313` reads**, **`156.5 MiB`** delivered, **`0` errors**, **`0` timeouts**, **`3` stalls > 5s (`0.96%`, max `9,453.68 ms`)**, median **`542.26 ms`**. RSS: Rust `1.7 → 52.7 MiB` (peak `120.2 MiB`), Backend `245.6 → 295.8 MiB` (peak `464.5 MiB`).
- **`control` (`DC=5`, 1800s / 30 min):** **`274` reads**, **`137.0 MiB`** delivered, **`2` errors (`0.73%`)**, **`2` timeouts** (both recovered automatically back to `9.9–33.6 ms`), **`20` stalls > 5s**, median **`26.30 ms`**, max **`13,370.67 ms`**. RSS: Rust `52.8 → 93.9 MiB` (flat plateau, peak `94.3 MiB`), Backend `297.6 → 470.4 MiB` (peak `471.9 MiB`).
- **Observation for future tuning:** Backend RSS plateaued around `~470 MiB` during the 60-min combined soak; worth auditing Python `_SLIDING_STREAM_BUFFER` eviction ceilings if multi-hour sessions expand further.
- **Isolated packet-loss (`tc netem`):** requires privileged `CAP_NET_ADMIN`; documented as blocked by environment permissions.
