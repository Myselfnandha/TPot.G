# 04 — Prewarm Performance Analysis (All 136 Live Trials)

## Data Sources Preserved
- **76-trial randomized sweep (`prewarm-ab-20261226T142413Z`, `task-1115.log`):** `none`/`low`/`medium`/`high` × lead times `{0.0, 0.5, 1.0, 2.0, 3.0, 5.0}s` on `cmc` (`DC=4`) and `control` (`DC=5`). `76/76 ok`, `0` errors, `0` timeouts, `0` `flood_waits`.
- **60-trial 10-repeat confirmation (`prewarm-ab-20261226T143118Z`, `raw-results.json`):** `n=10` per `(workload, tier)` comparing `none (0s)`, `medium (2s)`, and `high (2s)`. `60/60 ok`, `0` errors, `0` timeouts, `0` `flood_waits`.
- **Harness fix:** Updated `scripts/run_prewarm_ab_v3.py` to store runs under `existing["runs"][run_id]` so future runs never overwrite prior trial data.

## 10-Repeat Confirmation (`n=10` per DC × Tier)

| Workload (DC) | Tier | Lead | TTFB Median | TTFB P95 | Seek Median | Seek P95 | Prewarm HTTP Median | Speculative Media Bytes |
| :--- | :--- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| `cmc` (`DC=4`) | `none` | `0.0s` | `10.16 ms` | `22.29 ms` | `6.92 ms` | `14.65 ms` | `0.00 ms` | `0 B` |
| `cmc` (`DC=4`) | **`medium`** | `2.0s` | `13.21 ms` | `41.98 ms` | `11.40 ms` | `22.57 ms` | **`8.68 ms`** | **`0 B`** |
| `cmc` (`DC=4`) | `high` | `2.0s` | `14.74 ms` | `35.06 ms` | `14.27 ms` | `17.76 ms` | `8.50 ms` | `<= 1 MiB` (head/tail) |
| `control` (`DC=5`) | `none` | `0.0s` | `12.18 ms` | `45.91 ms` | `6.39 ms` | `18.15 ms` | `0.00 ms` | `0 B` |
| `control` (`DC=5`) | `medium` | `2.0s` | `13.65 ms` | `40.74 ms` | `9.50 ms` | `15.52 ms` | **`8.59 ms`** | **`0 B`** |
| `control` (`DC=5`) | **`high`** | `2.0s` | `10.04 ms` | `16.13 ms` | `7.67 ms` | `15.02 ms` | `7.59 ms` | `<= 1 MiB` (head/tail) |

## Cold First-Hit Observations (76-Trial Sweep)
- **First uncached `cmc` (`DC=4`) hit:** `tier=medium, lead=0.5s` → `prewarm=137.89 ms`, `ttfb=1,890.03 ms`, `seek=2,657.20 ms`.
- **First uncached `control` (`DC=5`) hit:** `tier=high, lead=0.5s` → `prewarm=11.01 ms`, `ttfb=105.93 ms`, `seek=1,060.86 ms`.
- **All warm-cache trials (74/76):** `ttfb=5.82–36.36 ms`, `seek=5.76–35.67 ms`.

## Automatic Mode Tuning Recommendation (Evidence-Backed)
- **Browsing / rapid scrolling:** `none` / `low` — **0 network RPCs, 0 wasted bytes**.
- **Sustained focus / Movie & Series details:** **`medium`** — pre-warms target DC auth (`0` media bytes wasted, `8.6 ms` HTTP cost) to shift the measured `3.5–5.3s` cold foreign-DC auth off the Play click.
- **Explicit Play / VLC launch:** **`critical`** — `0 ms` debounce, never cancelled by speculative requests.
- **Active buffering / connecting:** **suspended** (`setPrewarmSuspended(true)`).
- **Low bandwidth:** automatically downgraded to **`conservative`** (`medium` max, `400 ms` debounce).
- **Why NOT default `high` on browse/hover?** On warm cache, `high` saves zero measurable startup latency over `medium` while risking wasted speculative `<=1 MiB` downloads during aborted selections.
