# 03 — Cancellation & Wasted-Byte Analysis

## Measured Cancellation vs. Wasted Bytes (`raw-results.json`, `run_id: 20261226T135321Z`)
All trials are fresh cold starts on the exact same files (`active_accounts=1`).

| Config | Workload (DC) | `j_reqs` | `chunks_requested` | `chunks_cancelled` | Cancel Rate | Wasted Bytes | `libVLC` Cold Adv |
| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: |
| **D** (`1/1`) | Control (`DC=5`) | `5` | `19` | `13` | **`68.4%`** | `4.50 MiB` | `5,892.18 ms` |
| **A** (`0/0`) | Control (`DC=5`) | `5` | `22` | `13` | **`59.1%`** | `7.50 MiB` | `9,809.20 ms` |
| **C** (`0/1`) | Control (`DC=5`) | `5` | `25` | `13` | **`52.0%`** | `8.50 MiB` | `2,539.59 ms` |
| **B** (`1/0`) | Control (`DC=5`) | `5` | `29` | `5` | `17.2%` | **`11.50 MiB`** | `9,545.58 ms` |
| **B** (`1/0`) | CMC (`DC=4`) | `5` | `12` | `7` | **`58.3%`** | `3.82 MiB` | `12,125.71 ms` |

## Classification of Observed Cancellations
- **Normal VLC MKV probing:** Stream #1 (`bytes=0-`) cancelled by tail Cues probe; stream #2 (`107-`) cancelled by secondary tail probe.
- **Obsolete speculative read-ahead:** Unbounded `Range=bytes=0-` reports `total_chunks=1230–1560`, prompting speculative read-ahead chunks on the single socket before VLC finishes parsing its 107B–191KB header.
- **Duplicate `chunk 0` race (fixed):** Single-account `head_anchor` in `_prefetch_dual_anchors()` previously fired at `t=0.5s` bypassing Python singleflight dedup; now guarded with `len(active_clients) > 1`.
- **Android TV mitigation:** `android/tg_core_rust/src/server.rs` tracks `is_small_probe = content_length <= page_sz * 2` and skips `spawn_lookahead` on small MKV probes.
- **Latest-seek-wins preserved:** Session-generation HTTP `409` cancellation remains intact.
