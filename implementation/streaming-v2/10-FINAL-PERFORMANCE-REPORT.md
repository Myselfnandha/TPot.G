# 10 — Final Streaming-v2 Performance Report

## Executive Summary
This streaming-v2 investigation resolved the open question from the prior sequential A/B run, instrumented the full cold MKV critical path from live `journalctl` timestamps, quantified the 5-request probe-dance waste on identical live files, and landed **3 minimal, verified fixes** in [`backend/app/services/stream_engine.py`](file:///home/nandha/Desktop/desktop/TG_TOOL/backend/app/services/stream_engine.py).

## Key Conclusions (Measured Live)
1. **RTT variance — not `TPOTG_ADAPTIVE_TIMEOUT` — explains the prior Config B vs D delta.**
   - In the interleaved same-file benchmark ([`raw-results.json`](file:///home/nandha/Desktop/desktop/TG_TOOL/implementation/streaming-v2/raw-results.json)), home `DC=5` EWMA RTT alone swung **4.3x** (`325.7 ms` in C → `1,389.6 ms` in D), shifting `libVLC` cold advance from `2.54s` to `9.81s` and sustained throughput from `4.145 MB/s` to `0.165 MB/s`.
   - When `DC=4` RTT climbed from `1,539 ms` (prior run) to `2,536 ms` (interleaved run), **Config B (`1/0`)** slowed from `7.67s` to **`12.13s`** — matching **Config D (`1/1`)**'s prior `12.72s` at `2,346 ms` RTT.
2. **Hidden `3.5–5.3s` cross-DC auth overhead found in critical path.**
   - On cold `DC=4`, `ensure_dc_authed()` ran *before* `t_wire_start` was reset, hiding `5,281.7 ms` in the `19:17` trace (`TTFB=10.23s`, `wire=4.95s`) and `3,561.3 ms` in interleaved Config B (`TTFB=7.45s`, `wire=3.89s`).
   - Now instrumented via `ChunkTimingMetrics.t_dc_auth_ms` and logged as `auth=...ms`.
3. **5-request MKV probe dance wastes `3.82–11.50 MiB` per cold open.**
   - Observed consistently across all 5 completed live VLC probes (`j_reqs=5`, cancellation rate `17.2%–68.4%`).
   - Found and fixed two concrete bugs in `_prefetch_dual_anchors()`:
     - Off-by-one `tail_offset` missed the final 512 KiB EOF/Cues chunk on both CMC and Control files.
     - Single-account `head_anchor` prefetch bypassed Python singleflight dedup and duplicated `chunk 0` after `500 ms`.
4. **Operational finding during rapid benchmark restarts:**
   - Round 2 step 5 hit `OperationalError: database is locked` on Telethon's persistent SQLite session (`TimeoutStopSec=3` overlap). All temporary drop-ins were cleaned up cleanly in `finally:`.

## Deliverables Index (`implementation/streaming-v2/`)
1. [01-CRITICAL-PATH-TRACE.md](file:///home/nandha/Desktop/desktop/TG_TOOL/implementation/streaming-v2/01-CRITICAL-PATH-TRACE.md)
2. [02-MKV-PROBE-DANCE-ANALYSIS.md](file:///home/nandha/Desktop/desktop/TG_TOOL/implementation/streaming-v2/02-MKV-PROBE-DANCE-ANALYSIS.md)
3. [03-DC4-RTT-VARIANCE-ANALYSIS.md](file:///home/nandha/Desktop/desktop/TG_TOOL/implementation/streaming-v2/03-DC4-RTT-VARIANCE-ANALYSIS.md)
4. [04-INTERLEAVED-AB-BENCHMARK.md](file:///home/nandha/Desktop/desktop/TG_TOOL/implementation/streaming-v2/04-INTERLEAVED-AB-BENCHMARK.md)
5. [05-FAILURE-MODES-AND-RELIABILITY.md](file:///home/nandha/Desktop/desktop/TG_TOOL/implementation/streaming-v2/05-FAILURE-MODES-AND-RELIABILITY.md)
6. [06-IMPLEMENTED-FIXES.md](file:///home/nandha/Desktop/desktop/TG_TOOL/implementation/streaming-v2/06-IMPLEMENTED-FIXES.md)
7. [07-VERIFICATION-RESULTS.md](file:///home/nandha/Desktop/desktop/TG_TOOL/implementation/streaming-v2/07-VERIFICATION-RESULTS.md)
8. [08-RECOMMENDED-CONFIGURATION.md](file:///home/nandha/Desktop/desktop/TG_TOOL/implementation/streaming-v2/08-RECOMMENDED-CONFIGURATION.md)
9. [09-REMAINING-LIMITATIONS.md](file:///home/nandha/Desktop/desktop/TG_TOOL/implementation/streaming-v2/09-REMAINING-LIMITATIONS.md)
10. [10-FINAL-PERFORMANCE-REPORT.md](file:///home/nandha/Desktop/desktop/TG_TOOL/implementation/streaming-v2/10-FINAL-PERFORMANCE-REPORT.md)
11. [raw-results.json](file:///home/nandha/Desktop/desktop/TG_TOOL/implementation/streaming-v2/raw-results.json)

## Post-Patch Live Verification (`task-968`, Deployed & Verified)
Executed against live `tg-power-suite.service` (`PID 358360`) + `tg-rust-core.service` (`active_accounts: 1`, `ready: true` at `t=5s`).

| Metric | `cmc_v2_postpatch` (Foreign `DC=4`) | `control_v2_postpatch` (Home `DC=5`) |
| --- | ---: | ---: |
| `libVLC` cold timeline advance | **`10,809.92 ms`** (vs `16,548.63 ms` prior) | **`3,065.04 ms`** (vs `3,400.12 ms` prior) |
| `chunks_requested` / `cache_misses` | **`16 / 16`** (vs `24` prior) | **`28 / 28`** |
| `chunks_cancelled` | **`6`** (down from `13–16` prior!) | `17` |
| `timeouts` / `flood_waits` / `slow_requests` | **`0 / 0 / 0`** | **`0 / 0 / 0`** |
| `ewma_rtt_ms` (`min–max`) | `1,070.8 ms` (`380.9–3,511.6`) | `940.5 ms` (`182.8–1,318.0`) |
| Warm head TTFB median (P95) | **`13.08 ms`** (`24.08 ms`) | **`11.04 ms`** (`22.05 ms`) |
| Forward seek median (cold miss) | **`6.54 ms`** (`602.11 ms`) | **`10.56 ms`** (`1,175.82 ms`) |
| Backward seek median (cold miss) | **`7.65 ms`** (`607.39 ms`) | **`7.87 ms`** (`24.96 ms`) |
| Rapid seek median (P95) | **`13.08 ms`** (`718.00 ms`) | **`11.07 ms`** (`1,339.46 ms`) |
| Bounded Rust cache | `17` entries / `7.9 MiB` | shared |

`journalctl` verified the new `auth=...ms` critical-path field live (`[queue=0.0ms, rate=0.0ms, lease=0.0ms, auth=0.0ms, wire=0.0ms, src=RAM]`).

## Verification Status
- **Automated:** `43 passed in 9.19s` (streaming pytest suite) + `ruff check` clean + `rust_core` `23/23` + `android/tg_core_rust` `49/49` + Android Gradle `54/54` TV & Phone + `lintTvDebug` PASS.
- **Measured Live:** Round 1 interleaved A/B/C/D matrix + `19:17` `journalctl` critical-path trace + **post-patch live verification (`task-968`)**.
- **Optional Long-Duration Soak (Not Executed):** 30-minute continuous soak playback, concurrent background download interference, and isolated packet-loss injection.
