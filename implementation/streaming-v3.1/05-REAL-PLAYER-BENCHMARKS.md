# 05 — Real Player Benchmarks (`libVLC`, V3.1 Deployed)

## Environment
- `tg-rust-core` release binary SHA256: `142724c1888d69b186a9de9158f2c6534ad6c3e486df33e42bf3e60e59a9b67b` (`active_accounts: 1`, `cache_entries=32` / `16 MiB` default, Express adaptive timeout cap `15s`, EWMA outlier clamping enabled).
- Executed immediately after clean dual-service restart (100% cold DC auth + cold cache).
- Raw artifacts: `implementation/benchmarks/bench_cmc_v31.json`, `implementation/benchmarks/bench_control_v31.json`.

## Real `libVLC` Event Timeline

| Workload (DC) | `run_id` | `init_ms` | `opening_ms` | `playing_ms` | `vout_ms` | `first_timeline_advance_ms` | Chunks Completed | Timeouts | Bytes Delivered |
| :--- | :--- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| **`cmc_v31` (`DC=4`)** | `cmc_v31-20261226T175246Z` | `17.72 ms` | `38.51 ms` | `12,425.67 ms` | `12,548.04 ms` | **`12,689.42 ms`** | 4 | **0** | `1.74 MiB` |
| **`control_v31` (`DC=5`)** | `control_v31-20261226T175300Z` | `6.40 ms` | `26.77 ms` | `5,940.23 ms` | `6,042.04 ms` | **`6,269.85 ms`** | 4 | **0** | `1.69 MiB` |

## Live Service Memory Immediately After `libVLC` Validation

| Service | `MemoryCurrent` | `MemoryPeak` | `MemorySwapCurrent` |
| :--- | ---: | ---: | ---: |
| **`tg-rust-core`** | **`11.7 MiB`** | **`13.9 MiB`** | **`0 B`** |
| **`tg-power-suite`** | **`289.5 MiB`** | `2.0 GiB` (historical init peak) | **`0 B`** |

## Key Interpretation
- Real `libVLC` video output (`vout_ms`) and timeline progression (`first_timeline_advance_ms`) succeeded cleanly on both DCs with **0 timeouts** and **0 swap**.
- Cold startup variance between runs remains dominated by live Telegram DC RTT (`DC=5` uncached reads averaged **`4,113.85 ms`** vs `DC=4` **`999.63 ms`** in the immediately following alternating test — see `06-EXTENDED-STABILITY.md`).
