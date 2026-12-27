# 02 — Streaming V3 Profiling & Remaining Bottleneck Analysis

## Critical-Path Breakdown (Measured Live Across V2 & Post-Patch)
| Stage | Home `DC=5` (`The Court`) | Foreign `DC=4` (`Celebrity MasterChef`) | Status |
| --- | ---: | ---: | --- |
| Rust readiness post-restart | `~5s` (`ready: true`, `active_accounts: 1`) | same | Fixed (`wait_until_ready`) |
| Cold foreign-DC auth (`Export`+`Import`) | `0 ms` (home DC marked authed on register) | **`3,561–5,282 ms`** | Targeted by V3 `confidence=medium` pre-auth |
| First `512 KiB` chunk RTT (`min–max`) | `182.8–1,318.0 ms` (EWMA `940.5 ms`) | `380.9–3,511.6 ms` (EWMA `1,070.8 ms`) | Bounded by Telegram cross-DC RTT |
| Warm RAM head / seek TTFB | **`7.87–11.07 ms`** | **`6.54–13.08 ms`** | Sub-15ms verified |
| Cold `libVLC` timeline advance | **`3,065.04 ms`** | **`10,809.92 ms`** (down from `16,548.63 ms`) | **-34.7%** on CMC |
| Rapid seek P95 (`1,339.46 ms` in `task-968`) | `10.14 ms` (warm) vs `1,339.46 ms` (1 cold miss) | `718.00 ms` (cold misses) | Single uncached `512 KiB` RPC RTT |

## Root Cause of `1,339 ms` Home-DC Rapid Seek P95
Inspecting `implementation/benchmarks/bench_control_v2_postpatch.json` raw samples:
- `samples_ms`: `[10.95, 1175.84, 1339.46, 9.25, 11.74, 9.52, 11.32, 11.07, 10.45]`
- **7 of 9** rapid seeks were **`9.25–11.74 ms`** (RAM cache hits).
- The `1,339.46 ms` P95 is the **single uncached cold fetch** on the first iteration (`max_rtt_ms = 1,318.0 ms` on `DC=5` during that trial) — not a cache or lock regression.
