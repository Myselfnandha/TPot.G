# 05 — Seek Optimization

## Desktop/Backend Seek Performance (Measured Live, `task-867`)
| Metric | `cmc_tuned` (Foreign `DC=4`) | `control_tuned` (Home `DC=5`) |
| --- | ---: | ---: |
| Warm head TTFB median (P95) | **`9.17 ms`** (`23.12 ms`) | **`9.46 ms`** (`18.02 ms`) |
| Forward seek median (cold miss) | **`6.56 ms`** (`2,375.23 ms`) | **`6.51 ms`** (`1,439.25 ms`) |
| Backward seek median (cold miss) | **`6.10 ms`** (`3,088.33 ms`) | **`6.02 ms`** (`6.64 ms`) |
| Rapid seek median (P95) | **`8.47 ms`** (`2,427.53 ms`) | **`7.92 ms`** (`10.14 ms`) |

## Key Seek Fixes Applied
- **Exact final-chunk tail prefetch (`stream_engine.py`):** Fixed `((file_size - 1) // anchor_sz) * anchor_sz` so MKV Cues seek hits the exact final 512 KiB chunk.
- **Lane-tagged singleflight (`rust_core/src/stream.rs`):** Express seeks never inherit Bulk timeouts or block behind read-ahead.
- **Latest-seek-wins cancellation:** Superseded requests cancel via session generation (HTTP `409`).
- **Android TV seeks:**
  - `ExoPlayerEngine.kt`: `SeekParameters.CLOSEST_SYNC` + `DefaultExtractorsFactory` CBR seeking.
  - `LibMpvEngine.kt`: `hr-seek=no`, `hr-seek-framedrop=yes`.
  - `MpvNovaPlayerActivity.kt`: fixed backwards-seek jump in `performSeekBy()` and cancelled pending seeks cleanly in `seekBar.onStopTrackingTouch()`.
  - `android/tg_core_rust`: pinned head/tail index pages in `RamRingCache` (`MAX_PINNED_PAGES = 4`) so seeks never lose Cues/`moov`.
