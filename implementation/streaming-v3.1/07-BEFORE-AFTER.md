# 07 — Before vs After Comparison (V3.0 → V3.1)

| Dimension | V3.0 (Before) | V3.1 (After) | Change |
| :--- | :--- | :--- | :--- |
| **Desktop Rust `ChunkRingCache` limit** | `256` entries (`128 MiB`, `0.0%` hits `0/1,384`) | **`32` entries (`16 MiB`)** (`TPOTG_RUST_CACHE_ENTRIES`) | **−112 MiB (−87.5%) dead cache** |
| **`tg-rust-core` peak RAM / swap** | `193.7 MiB` RAM / `197.8 MiB` swap | **`13.9 MiB` RAM / `0 B` swap** (after live `libVLC`) | **−92.8% peak RAM, −100% swap** |
| **Express adaptive timeout cap** | `20s` (pushed to `19–20s` on DC=5 stalls) | **`15s`** (still above DC=4 `9.4s` & DC=5 `13.3s` spikes) | **−25% worst-case stall wait** |
| **Bulk adaptive timeout cap** | `35s` | **`30s`** | **−14.3% worst-case stall wait** |
| **EWMA RTT outlier handling** | Unclamped single-sample spikes poisoned EWMA | Clamped to `min(elapsed, max(ewma*3, 5000ms))` (`completed>=3`) | Prevents deadline poisoning |
| **Python `_SLIDING_STREAM_BUFFER` stale eviction** | Only on new stream key | **Periodic every `30s`** on any segment write | Bounds single-stream retention |
| **Python `prewarm_tail()` storage** | Double-pushed (`push_tail` + `push`) | Single push (`push_tail` only) | Removes duplicate tail bytes |
| **Python cache observability** | Counts only | `hits`, `misses`, `hit_ratio`, `evictions`, per-bucket bytes | Live auditability |
| **A/B benchmark raw preservation** | Overwrote `existing["v3_prewarm_ab"]` | Appends under `existing["runs"][run_id]` | Zero lost trial history |
| **Soak transient-error behavior** | Reset `offset=0` (masked stalls via Header Cache) | Retries same offset; wraps only on HTTP `416` | Accurate tail-latency stats |
| **Alternating uncached DC=5 vs DC=4** | Unseparated | **`DC=5: 4,113.85 ms` vs `DC=4: 999.63 ms`**, `0` errors | Proves DC-specific latency |
| **Rust test suite** | 23/23 (pre-V3.1) | **26/26 passed**, `clippy -D warnings` clean | +3 assertions (incl. outlier clamp) |
| **Backend buffer + prewarm tests** | 5/5 prewarm | **16/16 passed**, `ruff check` clean | All buffer contracts preserved |
