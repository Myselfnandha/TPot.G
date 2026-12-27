# 04 — Interleaved Live A/B/C/D Benchmark Methodology & Results

## Methodology
Script: [`scripts/run_interleaved_ab_v2.py`](file:///home/nandha/Desktop/desktop/TG_TOOL/scripts/run_interleaved_ab_v2.py)

- **Pinned identical media files across all configs:**
  - CMC (`DC=4`): *Celebrity Master Chef (2026) S01 EP38 TRUE.mkv* (`817,617,544 B`)
  - Control (`DC=5`): *ONLYHD4U The Court S01E56 War.mkv* (`644,554,120 B`)
- **Randomized schedule (`seed=20261226`, `--rounds 2`):**
  `[(1, 'D'), (1, 'A'), (1, 'C'), (1, 'B'), (2, 'A'), (2, 'C'), (2, 'B'), (2, 'D')]`
- **Isolation:** Temporary drop-ins in `/run/user/<uid>/systemd/user/tg-{rust-core,power-suite}.service.d/99-ab-bench-v2.conf`, verified against `/proc/<py_pid>/environ` and `GET http://127.0.0.1:8099/health`, always removed in `finally:`.
- **Workload order parity:** Alternated `(cmc, control)` vs `(control, cmc)` per step.

## Execution Coverage Note
- **Round 1 (steps 1–4, all 4 configs D/A/C/B): EXECUTED LIVE** and checkpointed to [`raw-results.json`](file:///home/nandha/Desktop/desktop/TG_TOOL/implementation/streaming-v2/raw-results.json).
- **Round 2 (steps 5–8): NOT COMPLETED** — step 5 (`Round 2 Config A`) timed out waiting for `tg-rust-core` `ready=true` after service restart (`45s` window). Cleanup `finally:` removed all temporary drop-ins cleanly.
- Because `n=1` per `(config, workload)` in Round 1, median == P95 == max per cell; full sample values and failure counts are reported directly without synthetic aggregation.

## Complete Round 1 Live Matrix

| Step | Config | Flags (`STREAM`/`TIMEOUT`) | Workload (DC) | Status | `libVLC` Cold Adv | Sustained `4 MiB` (TTFB) | `ewma_rtt_ms` (`min–max`) | `req / can` | Wasted Bytes |
| ---: | :---: | :---: | --- | --- | ---: | ---: | ---: | ---: | ---: |
| 1 | **D** | `1/1` | CMC (`DC=4`) | ERROR* | — | `512 KiB / 4 MiB` | — | — | — |
| 1 | **D** | `1/1` | Control (`DC=5`) | OK | `5,892.18 ms` | `0.165 MB/s` (`2,440.87 ms`) | `1,389.6` (`1,127.7–2,172.9`) | `19 / 13` | `4,718,364 B` |
| 2 | **A** | `0/0` | Control (`DC=5`) | OK | `9,809.20 ms` | `0.471 MB/s` (`2,947.83 ms`) | `1,242.7` (`437.7–3,475.2`) | `22 / 13` | `7,864,092 B` |
| 2 | **A** | `0/0` | CMC (`DC=4`) | ERROR* | — | `1,024 KiB / 4 MiB` | — | — | — |
| 3 | **C** | `0/1` | CMC (`DC=4`) | NO_VLC | `None` | `0.340 MB/s` (`6,072.84 ms`) | `None` | `0 / 0` | `0 B` |
| 3 | **C** | `0/1` | Control (`DC=5`) | OK | **`2,539.59 ms`** | **`4.145 MB/s`** (`286.84 ms`) | `325.7` (`116.6–887.0`) | `25 / 13` | `8,912,668 B` |
| 4 | **B** | `1/0` | Control (`DC=5`) | OK | `9,545.58 ms` | `1.874 MB/s` (`741.96 ms`) | `458.1` (`247.2–2,621.0`) | `29 / 5` | `12,058,396 B` |
| 4 | **B** | `1/0` | CMC (`DC=4`) | OK | `12,125.71 ms` | `0.324 MB/s` (`758.10 ms`) | `2,535.7` (`375.7–3,861.1`) | `12 / 7` | `4,002,524 B` |

\*`RemoteProtocolError: peer closed connection without sending complete message body` during the 4 MiB sustained GET on foreign `DC=4` (`active_accounts=1`).
