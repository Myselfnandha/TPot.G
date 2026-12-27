# 06 — Implemented Fixes (Minimal & Verified)

Only **3 targeted, non-hardcoded fixes** were applied to [`backend/app/services/stream_engine.py`](file:///home/nandha/Desktop/desktop/TG_TOOL/backend/app/services/stream_engine.py). No changes were made to `rust_core/src/stream.rs`, `android/`, or any unrelated WIP files.

## Change Summary (`+13 / -3` lines)

1. **Explicit `t_dc_auth_ms` Telemetry in `ChunkTimingMetrics`:**
   - Added `t_dc_auth_ms: float = 0.0` field to `ChunkTimingMetrics`.
   - Measured `await rust_bridge.ensure_dc_authed(...)` duration with `time.monotonic()` and accumulated it on `task_obj.metrics.t_dc_auth_ms`.
   - Added `auth={metrics.t_dc_auth_ms:.1f}ms` to the `Seek target chunk 1/... (TTFB)` log line.
   - **Why:** Previously, `t_wire_start` was reset after `ensure_dc_authed()`, hiding `3.5–5.3s` of cold cross-DC auth latency inside `TTFB - rust_wire_ms`.

2. **Fix `_prefetch_dual_anchors()` Tail Chunk Off-by-One:**
   - Before: `tail_offset = max(0, (file_size // anchor_sz - 1) * anchor_sz)` (prefetched the *second-to-last* 512 KiB chunk).
   - After: `tail_offset = max(0, ((file_size - 1) // anchor_sz) * anchor_sz)` (aligns to the actual final 512 KiB chunk containing EOF / MKV Cues).
   - **Why:** Verified on both live files that VLC's tail Cues probe (`bytes=817543708-` on CMC, `bytes=644529033-` on Control) lands in the final chunk, which the old formula missed by 512 KiB.

3. **Eliminate Single-Account Duplicate Head Prefetch:**
   - Before: `_prefetch_dual_anchors()` launched `_download_chunk_from_mtproto(0, anchor_sz, ...)` after `500 ms` whenever `head_anchor` was not yet cached — which is *always* true on cold opens (`>1.2s` DC=5, `>3.9s` DC=4).
   - After: guarded with `if len(active_clients) > 1 and not head_anchor and not stop_event.is_set():`.
   - **Why:** On single-account streams, `pipelined_chunk_producer()` is already fetching `chunk 0` on the sole account; firing a second un-deduplicated head RPC bypassed Python's `_chunk_task_registry` singleflight and added unnecessary contention.

## Benchmark Script Fix
- Updated [`scripts/run_interleaved_ab_v2.py`](file:///home/nandha/Desktop/desktop/TG_TOOL/scripts/run_interleaved_ab_v2.py) to parse optional `auth=...ms` in `_RE_TTFB` and accept `< 500` on `/api/health`.
