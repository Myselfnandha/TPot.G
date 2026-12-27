# 02 — MKV Probe Dance & Wasted-Byte Analysis

## Phenomenon
Every live `libVLC` (`VLC/3.0.21` / `VLC/3.0.24`) cold MKV open executed **5 HTTP Range requests** on both CMC (`DC=4`) and The Court (`DC=5`):

1. `Range=bytes=0-` (unbounded) — reads EBML header, keeps downloading while VLC demuxer inspects header
2. `Range=bytes=<EOF-25KB>-` (or `EOF-73KB` on CMC) — tail Cues index probe; cancels stream #1
3. `Range=bytes=107-` (or `140-`) — re-opens unbounded stream from end of EBML header (served from RAM in `6–106 ms`)
4. `Range=bytes=<EOF-2.3KB>-` — secondary tail probe; cancels stream #2
5. `Range=bytes=121-` (or `191421-`) — Cluster 0 playback start

## Measured Live Wasted Bytes (`raw-results.json`, `run_id: 20261226T135321Z`)

Every trial below is a fresh cold start (restarted `tg-rust-core` + `tg-power-suite`, empty caches) on the **exact same files**:

| Config | Workload (DC) | `j_reqs` | `chunks_requested` | `chunks_cancelled` | Cancel Rate | Wasted Bytes Cancelled | `libVLC` Advance |
| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: |
| **D** (`1/1`) | Control (`DC=5`) | `5` | `19` | `13` | **`68.4%`** | `4,718,364 B` (`4.50 MiB`) | `5,892.18 ms` |
| **A** (`0/0`) | Control (`DC=5`) | `5` | `22` | `13` | **`59.1%`** | `7,864,092 B` (`7.50 MiB`) | `9,809.20 ms` |
| **C** (`0/1`) | Control (`DC=5`) | `5` | `25` | `13` | **`52.0%`** | `8,912,668 B` (`8.50 MiB`) | `2,539.59 ms` |
| **B** (`1/0`) | Control (`DC=5`) | `5` | `29` | `5` | `17.2%` | **`12,058,396 B` (`11.50 MiB`)** | `9,545.58 ms` |
| **B** (`1/0`) | CMC (`DC=4`) | `5` | `12` | `7` | **`58.3%`** | `4,002,524 B` (`3.82 MiB`) | `12,125.71 ms` |

## Why This Happens
1. **Unbounded Request #1 triggers aggressive read-ahead:**
   `bytes=0-` reports `total_chunks=1230` (Control) or `1560` (CMC). As soon as `chunk 0` finishes, `pipelined_chunk_producer()` ramps up `allowed_in_flight` to `2 → 6` chunks before VLC finishes parsing the 107–191 KB header and issuing its tail Cues seek.
2. **All speculative chunks compete on a single MTProto account/socket:**
   With `active_accounts=1`, cancelling `13` of `19–25` RPCs wastes bandwidth and causes head-of-line stalls behind tail index reads on foreign `DC=4`.
3. **Pre-fix `_prefetch_dual_anchors()` tail off-by-one bug:**
   `tail_offset = (file_size // 524288 - 1) * 524288` prefetched the *second-to-last* 512 KiB chunk instead of the *final* chunk containing EOF/Cues:
   - CMC (`817,617,544 B`): prefetched `[816,840,704 .. 817,364,992)`, **missing** VLC's `bytes=817543708-` in chunk `1559` (`[817,364,992 .. 817,617,544]`).
   - Control (`644,554,120 B`): prefetched `[643,825,664 .. 644,349,952)`, **missing** VLC's `bytes=644529033-` in chunk `1229` (`[644,349,952 .. 644,554,120]`).
4. **Pre-fix `_prefetch_dual_anchors()` single-account head duplicate:**
   Waking up at `t=0.5s` when `chunk 0` is still in flight (`>500 ms` on every cold open) triggered a redundant `_download_chunk_from_mtproto(0, ...)` call bypassing Python's `_chunk_task_registry` singleflight dedup.
