# 03 — DC4 RTT Variance vs Config Flags

## Question
In the previous sequential A/B run (`implementation/streaming-optimization/ab-live-results.json`, `run_id: 20261226T134050Z`), **Config B (`1/0`)** beat **Config D (`1/1`)** on cold `libVLC` (`7.67s` vs `12.72s`) and sustained throughput (`0.699` vs `0.205 MB/s`). Was that caused by `TPOTG_ADAPTIVE_TIMEOUT` or by transient cross-DC RTT variance + different files?

## Evidence From Interleaved Same-File Benchmark (`raw-results.json`)
`scripts/run_interleaved_ab_v2.py` pinned the **exact same CMC (`DC=4`) and Control (`DC=5`) messages** and randomized execution order (`D -> A -> C -> B` in Round 1).

| Run Source | Config | Workload (DC) | `ewma_rtt_ms` | `min–max RTT` | `libVLC` Cold Advance | Sustained `4 MiB` |
| --- | --- | --- | ---: | ---: | ---: | ---: |
| Prior Sequential (`ab-live`) | A (`0/0`) | CMC (`DC=4`) | `3,482.9 ms` | — | `13,544.15 ms` | `0.265 MB/s` |
| Prior Sequential (`ab-live`) | B (`1/0`) | CMC (`DC=4`) | `1,539.2 ms` | — | `7,666.07 ms` | `0.699 MB/s` |
| Prior Sequential (`ab-live`) | C (`0/1`) | CMC (`DC=4`) | `7,523.1 ms` | max `18.5s` | ERROR | ERROR (`1/4 MiB`) |
| Prior Sequential (`ab-live`) | D (`1/1`) | CMC (`DC=4`) | `2,346.2 ms` | max `12.3s` | `12,723.70 ms` | `0.205 MB/s` |
| **Interleaved v2** | **C (`0/1`)** | Control (`DC=5`) | `325.7 ms` | `116.6–887.0` | **`2,539.59 ms`** | **`4.145 MB/s`** |
| **Interleaved v2** | **B (`1/0`)** | Control (`DC=5`) | `458.1 ms` | `247.2–2,621.0` | `9,545.58 ms` | `1.874 MB/s` |
| **Interleaved v2** | **D (`1/1`)** | Control (`DC=5`) | `1,389.6 ms` | `1,127.7–2,172.9` | `5,892.18 ms` | `0.165 MB/s` |
| **Interleaved v2** | **A (`0/0`)** | Control (`DC=5`) | `1,242.7 ms` | `437.7–3,475.2` | `9,809.20 ms` | `0.471 MB/s` |
| **Interleaved v2** | **B (`1/0`)** | CMC (`DC=4`) | `2,535.7 ms` | `375.7–3,861.1` | `12,125.71 ms` | `0.324 MB/s` |

## Conclusion
1. **Network RTT variance overwhelmingly dominates flag deltas.**
   - Even on *home* `DC=5`, `ewma_rtt_ms` swung **4.3x** (`325.7 ms` in C vs `1,389.6 ms` in D), shifting `libVLC` cold advance from `2.54s` to `9.81s` and sustained throughput from `4.145 MB/s` to `0.165 MB/s`.
   - Under `TPOTG_ADAPTIVE_TIMEOUT=0` (**B**), when `DC=4` RTT was `1,539 ms` (prior run) it finished in `7.67s`, but when `DC=4` RTT climbed to `2,536 ms` (interleaved run) it took `12.13s` — matching D's `12.72s` at `2,346 ms` RTT almost identically!
2. **Startup ramp (`TPOTG_ADAPTIVE_STREAMING`) does NOT differentiate cold `chunk 0` latency.**
   Cold `libVLC` advance is governed by:
   - `ensure_dc_authed(DC=4)` (`3.5–5.3s` when cold)
   - `chunk 0` single-RPC RTT (`3.9–4.9s` on `DC=4`, `0.9–3.8s` on `DC=5`)
   - VLC's tail Cues probe + re-open dance
3. **Why Config D (`1/1`) remains safer than B (`1/0`) on foreign DCs:**
   `TPOTG_ADAPTIVE_TIMEOUT=1` keeps Python's request timeout strictly above Rust's EWMA-scaled Express budget (`12–22s` head / `16–24s` media player), preventing premature `TimeoutError` aborts at `8.0s` when `DC=4` spikes to `10–18.5s`.
