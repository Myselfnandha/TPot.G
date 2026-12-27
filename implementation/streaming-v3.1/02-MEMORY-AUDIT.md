# 02 — Memory Audit & Bounded Resource Engineering (V3.1)

## Observed V3.0 Memory Footprint (Live Services)

| Service | Configured Cache Limit | Measured Actual Usage | Peak RAM | Peak Swap | Hit Ratio |
| :--- | :--- | :--- | :--- | :--- | :--- |
| **`tg-rust-core`** (`PID 377716`) | `256 × 512 KiB = 128 MiB` | `cache_entries=256`, `cache_bytes=134,217,728` | **`193.7 MiB`** | **`197.8 MiB`** | **`0.0%` (`0 / 1,384`)** |
| **`tg-power-suite`** (`PID 373399`) | `TOTAL_GLOBAL_RAM_BUDGET = 256 MiB` | `295–471 MiB` during soak | **`2.2 GiB`** | **`317.9 MiB`** | Active (Header/Tail/Ring) |

## Specific Defects Found

1. **Redundant 128 MiB Rust `ChunkRingCache` (`0.0%` hit ratio):**
   - On desktop, Python `_SLIDING_STREAM_BUFFER` intercepts repeat reads before calling `tg-rust-core`. Rust's `256`-entry (`128 MiB`) ring cache therefore stored `128 MiB` of dead duplicate bytes that were never hit once across 1,384 requests.
   - **V3.1 Fix (`rust_core/src/main.rs`):** Reduced desktop default from `256` → **`32` entries (`16 MiB`)**, configurable via `TPOTG_RUST_CACHE_ENTRIES` (`8..=512`). Saves **`112 MiB` of dead RAM/swap** immediately.

2. **Stale eviction only ran on new stream keys (`backend/app/services/stream_buffer.py`):**
   - `_evict_stale()` was only invoked inside `if key not in self._segments:`. During long single-stream playback, expired `_retained_until` entries and idle streams older than `EVICT_AGE` (`300s`) stayed pinned indefinitely.
   - **V3.1 Fix:** Added throttled periodic eviction (`>=30s` interval via `_last_evict_ts`) on every segment write.

3. **Tail double-push (`backend/app/services/stream_buffer.py` `prewarm_tail()`):**
   - `prewarm_tail()` called both `self.push_tail(...)` and `self.push(...)`, double-storing tail chunks across `_tails` and `_segments`.
   - **V3.1 Fix:** Removed the redundant `self.push(...)` call; `get_slice()` already checks `self._tails`.

4. **Missing cache observability (`StreamSlidingBuffer.get_stats()`):**
   - Added `_hits`, `_misses`, `_evictions`, `hit_ratio`, `global_budget_bytes`, `header_bytes`, `tail_bytes`, `segment_bytes`, and `retained_keys_count` for live memory auditing without guessing.

5. **Contiguous `bytearray` merge fragmentation (documented follow-up):**
   - `_push_for_key()` still merges adjacent/overlapping segments with `bytearray(max_e - min_s)` up to `MAX_RING_SIZE` (`192 MiB`). Replacing contiguous segment merging with a paged `512 KiB` block map (like Rust's `ChunkRingCache`) is the recommended V3.2 structural upgrade to eliminate CPython large-allocation fragmentation entirely.
