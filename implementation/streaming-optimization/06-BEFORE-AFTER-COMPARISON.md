# 06 — Before / After Comparison (Live A/B + Post-Tuning)

## 1. Controlled Live A/B Matrix (`ab-live-results.json`, `run_id: 20261226T134050Z`)
Executed against live systemd services (`active_accounts: 1`, verified flags in `/proc/<pid>/environ` and `/health`).

| Config | `TPOTG_ADAPTIVE_STREAMING` | `TPOTG_ADAPTIVE_TIMEOUT` | CMC (`DC=4`) 4 MiB Sustained | CMC `libVLC` Cold Advance | CMC `DC=4` EWMA RTT | CTRL (`DC=5`) 4 MiB Sustained | CTRL `libVLC` Cold Advance |
| --- | :---: | :---: | ---: | ---: | ---: | ---: | ---: |
| **A** | `0` | `0` | `0.265 MB/s` | `13,544.15 ms` | `3,482.9 ms` | `0.410 MB/s` | `2,773.83 ms` |
| **B** | `1` | `0` | **`0.699 MB/s`** | **`7,666.07 ms`** | `1,539.2 ms` | **`3.678 MB/s`** | `2,797.22 ms` |
| **C** | `0` | `1` | ERROR (`1 MB/4 MB`)* | — | `7,523.1 ms` (max `18.5s`) | `1.953 MB/s` | `3,407.13 ms` |
| **D** | `1` | `1` | `0.205 MB/s` | `12,723.70 ms` | `2,346.2 ms` (max `12.3s`) | ERROR (`HTTP 404` deleted msg) | — |

\*Single-request Telegram `DC=4` RTT swing hit `18,513.7 ms` in Config C. Under Config A's pre-fix `8.0s` head timeout, an earlier run aborted hard with `TimeoutError` at `8.0s`.

## 2. Key Findings That Drove Final Tuning
1. **Python 8s Head Timeout Mismatch (Fixed):**
   - `stream_engine.py` capped `is_head_chunk` at `8.0s` (`rust_total_budget = 10.0s`), cutting off Rust's `10–20s` Express RPCs prematurely on foreign `DC=4`.
   - With `TPOTG_ADAPTIVE_TIMEOUT=1`, Python now scales `rust_timeout` strictly above Rust's budget (`12–22s` head, `16–24s` media player), so Rust owns stale-socket eviction cleanly.
2. **Cold MKV Startup Cancel Ratio (`65–67%`) on Foreign `DC=4`:**
   - `libVLC` probes head → seeks tail Cues → seeks back to Cluster 0, cancelling `12–16` of `18–24` RPCs.
   - Added a **hysteresis-based bounded feedback controller** (`fb_single_cap` in `stream_engine.py`): stays conservative during MKV startup, scales `4–8` only when `next_to_deliver >= 4` and RTT is stable, and backs down immediately on congestion streaks, retries, or cooldowns.
3. **`cache_misses` Double-Count Bug (Fixed):**
   - Removed the redundant pre-loop `self.cache.get(&key)` in `rust_core/src/stream.rs`. Verified **exact 1:1** live (`chunks_requested == cache_misses`).

## 3. Post-Tuning Live Verification (`task-867`, Binary `cc892262...`)
Active configuration: **D (`TPOTG_ADAPTIVE_STREAMING=1`, `TPOTG_ADAPTIVE_TIMEOUT=1`) + bounded feedback controller**.

| Metric | `cmc_tuned` (Foreign `DC=4`) | `control_tuned` (Home `DC=5`) |
| --- | ---: | ---: |
| `chunks_requested` / `cache_misses` | `24 / 24` (exact 1:1) | `32 / 32` (exact 1:1) |
| `chunks_timed_out` / `chunks_failed` / `flood_waits` | **`0 / 0 / 0`** | **`0 / 0 / 0`** |
| `slow_requests` | **`0`** | **`0`** |
| `ewma_rtt_ms` (`min`–`max`) | `2,853.0 ms` (`1,624–5,078`) | `552.2 ms` (`139–1,421`) |
| Warm head TTFB median (P95) | **`9.17 ms`** (`23.12 ms`) | **`9.46 ms`** (`18.02 ms`) |
| Forward seek median (cold miss) | **`6.56 ms`** (`2,375.23 ms`) | **`6.51 ms`** (`1,439.25 ms`) |
| Backward seek median (cold miss) | **`6.10 ms`** (`3,088.33 ms`) | **`6.02 ms`** (`6.64 ms`) |
| Rapid seek median (P95) | **`8.47 ms`** (`2,427.53 ms`) | **`7.92 ms`** (`10.14 ms`) |
| Cold `libVLC` timeline advance | `16,548.63 ms` | `3,400.12 ms` |
| Bounded Rust cache memory | `15.9 MiB` (`33` entries) | shared |
| Active Telegram accounts | `1` | `1` |

> **Honesty Note on Network Variance:** Foreign `DC=4` exhibits wide real-world RTT variance (`296 ms`–`18,513 ms` observed across runs). Warm/cached latency and reliability improved decisively (`0` timeouts, `0` errors, `0` `PyFallback`, `6–9 ms` warm TTFB/seeks), while cold single-account `DC=4` playback remains fundamentally bounded by Telegram cross-DC RTT.
