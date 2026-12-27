# 03 — Tail Latency Optimization (V3.1)

## Root Tail-Latency Defects & Fixes

| Mechanism | V3.0 Behavior | V3.1 Hardening | Expected Impact |
| :--- | :--- | :--- | :--- |
| **Express adaptive timeout cap** (`rust_core/src/stream.rs`) | `base=10s`, `max_cap=20s`, `mult=4.5×` | `base=10s`, **`max_cap=15s`**, `mult=4.0×` | Cuts worst-case hung-socket wait by **25%** (`20s → 15s`) while remaining above DC=4 `9.4s` & DC=5 `13.3s` spikes. |
| **Bulk adaptive timeout cap** (`rust_core/src/stream.rs`) | `base=20s`, `max_cap=35s`, `mult=5.0×` | `base=20s`, **`max_cap=30s`**, `mult=4.5×` | Tighter recovery on stalled background chunks without aborting healthy slow transfers. |
| **EWMA outlier clamping** (`DcMetrics::record_rtt`) | Unclamped single-sample spikes poisoned EWMA | Clamps `ewma_sample = min(elapsed_ms, max(ewma * 3.0, 5000.0))` after `completed >= 3` while preserving true `max_rtt_ms` & `slow_requests` | Prevents one transient 13s–30s Telegram stall from stretching future deadlines to the ceiling. |
| **Rust cache bloat & swap thrash** (`rust_core/src/main.rs`) | `256` entries (`128 MiB`, `197.8 MiB` peak swap, `0.0%` hits) | **`32` entries (`16 MiB`)** default (`TPOTG_RUST_CACHE_ENTRIES`) | Eliminates `112 MiB` of dead duplicate memory and swap latency. |
| **FLOOD_WAIT compliance** | Strict server-imposed deadline enforcement | **Unchanged** — Express fail-fast returns remaining wait; Bulk waits full deadline. | Zero premature retries. |

## Verification
- `rust_core/src/stream.rs::test_adaptive_timeout_and_per_dc_metrics` updated and extended to assert:
  - Express timeout cap `<= 15s`.
  - Single `30,000 ms` outlier spike is clamped for EWMA (`ewma < prev + 1500 ms`) while still recording `max_rtt_ms == 30_000.0` and `slow_requests`.
