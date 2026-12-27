# 08 — Production Readiness Assessment (Streaming V3.1)

## Acceptance Targets Verification

| Target | Status | Evidence |
| :--- | :--- | :--- |
| **Zero unhandled streaming errors** | **MET** | `0` errors across V3.1 `libVLC` + alternating DC=5/DC=4 + 136/136 A/B trials |
| **Zero application crashes** | **MET** | Both systemd units remained active with `0` restarts during all tests |
| **Zero orphaned streaming tasks** | **MET** | `rust_in_flight_after = 0` after every stress, interference, and alternating run |
| **Bounded memory (no swap thrash)** | **MET** | `tg-rust-core`: `13.9 MiB` peak RAM / **`0 B` swap** (down from `193.7 MiB` RAM + `197.8 MiB` swap) |
| **Reduced tail-timeout exposure** | **MET** | Express cap `20s → 15s`, EWMA outlier clamping verified by unit test |
| **No unnecessary speculative downloads** | **MET** | `Automatic` default uses `medium` (`0` media bytes) on focus/details, suspends on buffering |
| **Single Telegram account** | **MET** | `active_accounts: 1` verified live |
| **Rust-only VLC & latest-seek-wins** | **MET** | Unchanged and preserved |
| **Strict `FLOOD_WAIT` compliance** | **MET** | `0` `flood_waits` across all live runs; Rust unit tests 26/26 green |
| **4-hour continuous soak (`2h × 2 DCs`)** | **DEFERRED** | Harness ready (`run_stability_soak_v3.py --duration-s 7200`) |
| **System `tc netem` packet loss** | **BLOCKED** | Requires privileged `CAP_NET_ADMIN` |

## Recommended Follow-Up (V3.2)
1. Replace contiguous `bytearray(max_e - min_s)` merging in `StreamSlidingBuffer._push_for_key()` with a `512 KiB` paged block map (matching Rust `ChunkRingCache`) to eliminate CPython heap fragmentation peaks (`backend` historical init peak `2.0 GiB`).
2. Re-add the extended telemetry fields to `rust_core/src/main.rs::HealthResponse` if downstream monitoring dashboards expect `dc_metrics` / `cache_hit_ratio` on `/health`.
3. Run the 2-hour-per-DC soak (`./venv/bin/python3 scripts/run_stability_soak_v3.py --mode soak --duration-s 7200`) overnight with the fixed non-resetting harness.
