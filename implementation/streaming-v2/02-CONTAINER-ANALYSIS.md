# 02 — Container Analysis (MKV Range Patterns)

Every live `libVLC` (`VLC/3.0.21` / `VLC/3.0.24`) cold MKV open executed **5 HTTP Range requests** on both **Celebrity MasterChef (`DC=4`, `817,617,544 B`)** and **The Court (`DC=5`, `644,554,120 B`)**:

1. `Range=bytes=0-` (unbounded) — EBML header, Segment info, SeekHead, Tracks.
2. `Range=bytes=<EOF-25KB>-` (or `EOF-73KB` on CMC) — tail Cues index probe; cancels stream #1.
3. `Range=bytes=107-` (or `140-`) — re-opens unbounded stream from end of EBML header (served from RAM in `6–106 ms`).
4. `Range=bytes=<EOF-2.3KB>-` — secondary tail probe; cancels stream #2.
5. `Range=bytes=121-` (or `191,421-`) — Cluster 0 playback start.

## Key Container Bug Found & Fixed
In `backend/app/services/stream_engine.py`, `_prefetch_dual_anchors()` had a **tail off-by-one error**:
- **Before:** `tail_offset = (file_size // 524288 - 1) * 524288` prefetched the *second-to-last* 512 KiB chunk, **missing** VLC's actual EOF/Cues chunk on both files (CMC chunk `1559`, Control chunk `1229`).
- **After:** `tail_offset = ((file_size - 1) // 524288) * 524288` hits the exact final chunk containing EOF/Cues.

## Android TV Rust Cache Improvement
In `android/tg_core_rust/src/cache.rs`, `RamRingCache::insert_pinned` pins head & tail index pages (`MAX_PINNED_PAGES = 4`, capped at `max_bytes / 4`) so seeks do not evict MKV Cues / MP4 `moov` atoms after reading past 32 MiB.

See also detailed byte trace in [02-MKV-PROBE-DANCE-ANALYSIS.md](file:///home/nandha/Desktop/desktop/TG_TOOL/implementation/streaming-v2/02-MKV-PROBE-DANCE-ANALYSIS.md).
