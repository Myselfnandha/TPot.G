# 06 — Extended Stability & Alternating DC Isolation (V3.1)

## Alternating Uncached DC Isolation Test (`alternating-results.json`)

To definitively separate **DC-specific Telegram latency** from accumulated memory/session aging, we ran 8 alternating **uncached** `512 KiB` Range requests (`DC=5 → DC=4 → DC=5 → DC=4`, offsets `24, 48, 72, 96 MiB`) immediately after a clean V3.1 dual-service restart:

| Step | Workload (DC) | Offset | HTTP | Bytes | Elapsed | `tg-rust-core` RSS | `tg-power-suite` RSS |
| ---: | :--- | ---: | ---: | ---: | ---: | ---: | ---: |
| 1 | `control` (`DC=5`) | `24 MiB` | 206 | `524,288` | `2,853.1 ms` | `11.7 MiB` | `291.1 MiB` |
| 2 | `cmc` (`DC=4`) | `24 MiB` | 206 | `524,288` | `949.2 ms` | `12.7 MiB` | `292.2 MiB` |
| 3 | `control` (`DC=5`) | `48 MiB` | 206 | `524,288` | `4,504.7 ms` | `13.1 MiB` | `293.2 MiB` |
| 4 | `cmc` (`DC=4`) | `48 MiB` | 206 | `524,288` | `1,060.5 ms` | `13.6 MiB` | `295.2 MiB` |
| 5 | `control` (`DC=5`) | `72 MiB` | 206 | `524,288` | `3,839.4 ms` | `14.3 MiB` | `295.3 MiB` |
| 6 | `cmc` (`DC=4`) | `72 MiB` | 206 | `524,288` | `846.7 ms` | `15.0 MiB` | `296.7 MiB` |
| 7 | `control` (`DC=5`) | `96 MiB` | 206 | `524,288` | `4,388.3 ms` | `15.0 MiB` | `297.1 MiB` |
| 8 | `cmc` (`DC=4`) | `96 MiB` | 206 | `524,288` | `1,050.1 ms` | `15.8 MiB` | `298.4 MiB` |

- **`control` (`DC=5`):** median **`4,113.85 ms`**, max `4,504.68 ms`, **`0` errors**.
- **`cmc` (`DC=4`):** median **`999.63 ms`**, max `1,060.47 ms`, **`0` errors**.
- **`rust_in_flight_after = 0`**, **`timeouts_delta = 0`**.
- **Conclusion:** Home `DC=5` is genuinely **4.1× slower** per uncached `512 KiB` RPC right now than foreign `DC=4` even on a brand-new restart with `12–16 MiB` RSS.

## Previously Completed V3.0 Stability Suite (Reused Evidence)
- **60-min dual-DC soak (`implementation/streaming-v3/stability-results.json`):** `cmc` (`DC=4`) 313 reads / 0 errors / 0 timeouts; `control` (`DC=5`) 274 reads / 2 recovered timeouts.
- **Prewarm cancellation storm + cross-DC seeks:** `12/12` prewarm ok, `6/6` seeks ok (median `569.8 ms`, max `662.57 ms`).
- **Concurrent background download interference:** `8 MiB` DC=5 download + 4 foreground DC=4 VLC ranges (`18.32–776.67 ms`, `0` timeouts, `0` `flood_waits`).

## Explicitly Deferred / Blocked Items
- **Full 2-hour-per-DC (4-hour total) continuous soak:** Deferred beyond this session; harness fixed (`scripts/run_stability_soak_v3.py` no longer resets `offset=0` on transient errors and reports P50/P90/P95/P99). Run with `./venv/bin/python3 scripts/run_stability_soak_v3.py --mode soak --duration-s 7200`.
- **System-level packet loss (`tc netem`):** `BLOCKED_REQUIRES_NET_ADMIN` (`CAP_NET_ADMIN` unavailable).
