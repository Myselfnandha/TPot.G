# 01 — Stall & Timeout Root Cause Analysis (V3.0 60-Minute Soak)

## Executive Finding

During the 60-minute dual-DC V3.0 soak (`implementation/streaming-v3/stability-results.json`, `2026-12-26T14:33:35Z–15:33:37Z`), **home DC=5 (`control`)** experienced **20 slow reads (`>=5s`) and 2 timeouts**, whereas **foreign DC=4 (`cmc`)** experienced only **3 slow reads (`>=5s`) and 0 timeouts**.

**DC=5 was NOT stalled by Python GIL/GC, semaphore contention, or event-loop blocking.** It was caused by **four compounding mechanisms**:

1. **Real Telegram DC=5 transient server degradation (`20:33–21:03 IST`):**
   - `tg-rust-core` `/health` telemetry recorded:
     - `DC=5`: `requests=120`, `completed=118`, `timeouts=2`, `errors=0`, `slow_requests=3`, **`ewma_rtt_ms=4,776.4 ms`** (`min=192.2 ms`, **`max=13,323.3 ms`**).
     - `DC=4`: `requests=1,264`, `completed=1,210`, `timeouts=0`, `errors=2`, `slow_requests=6`, **`ewma_rtt_ms=1,502.4 ms`** (`min=329.6 ms`, **`max=9,416.2 ms`**).
   - At `20:38:54 IST`, Telethon's background update channel on DC=5 independently logged: `RpcCallFailError: Telegram is having internal issues, please try again later. (caused by GetChannelDifferenceRequest)`.
   - Comparing end-to-end soak latency against Rust's RPC timer on the worst DC=5 read: `13,370.7 ms` (HTTP) − `13,323.3 ms` (Rust MTProto `GetFile`) = **`47.4 ms`** total Python/HTTP/proxy overhead (`0.35%`).

2. **Two Express-lane timeouts (`19s` and `20s`) poisoned by adaptive timeout ceiling:**
   - `2026-12-26 20:45:15`: `WARNI [rust_bridge] Rust stream_chunk failed: 502 MTProto GetFile timed out after 19s`
   - `2026-12-26 20:58:21`: `WARNI [rust_bridge] Rust stream_chunk failed: 502 MTProto GetFile timed out after 20s`
   - Because `DcMetrics::record_rtt()` fed unclamped spike RTTs straight into `EWMA` (`ALPHA=0.25`) and `adaptive_timeout_secs()` allowed Express timeouts up to `20s` (`ceil(ewma_s * 4.5)`), the DC=5 stall pushed subsequent timeouts straight to `19–20s`, forcing the caller to wait up to 20s on a hung socket before eviction.

3. **Soak harness `offset = 0` reset amplified header-cache cycling:**
   - On non-206 responses (`502`/timeout), `scripts/run_stability_soak_v3.py` executed `offset = 0`, immediately re-reading `0..16 MiB` from Python `_SLIDING_STREAM_BUFFER`'s Header Cache at `9.9–33 ms`.
   - That masked DC=5's **median** down to `26.3 ms` while uncached bursts past `16 MiB` produced **`p90 = 4,218.2 ms`**, **`p95 = 5,808.9 ms`**, **`p99 = 10,520.3 ms`**, and **`max = 13,370.7 ms`**.

4. **Severe double-caching & swap pressure (see `02-MEMORY-AUDIT.md`):**
   - `tg-rust-core` held **`128 MiB` (`256 × 512 KiB`)** in `ChunkRingCache` with **`0` hits / `1,384` misses (`0.0%` hit ratio)**, peaking at **`193.7 MiB` RAM + `197.8 MiB` swap**.
   - `tg-power-suite` peaked at **`2.2 GiB` RSS + `317.9 MiB` swap**.

## Distribution Comparison (V3.0 60-Minute Soak)

| Workload | `n` | Min | P50 | P90 | P95 | P99 | Max | Slow (`>=5s`) | Errors | Timeouts |
| :--- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| **`cmc` (`DC=4`)** | 313 | `12.8 ms` | `542.3 ms` | `942.5 ms` | `1,367.0 ms` | `3,983.2 ms` | `9,453.7 ms` | **3 (0.96%)** | **0** | **0** |
| **`control` (`DC=5`)** | 274 | `9.9 ms` | `26.3 ms` | `4,218.2 ms` | `5,808.9 ms` | `10,520.3 ms` | `13,370.7 ms` | **20 (7.30%)** | **2 (0.73%)** | **2** |

## Slow-Read Timeline (`control` DC=5 — Burst Clustering)
- **Burst 1 (`15:07:37–15:09:57Z`):** `idx=38, 40, 51, 52, 53, 54` (`5.29–6.30s`)
- **Burst 2 (`15:11:53–15:14:51Z`):** `idx=68, 73, 89` (`5.32–5.81s`)
- **Burst 3 (`15:23:42–15:27:56Z`):** `idx=186, 188, 192, 193, 196, 197, 198, 200, 201, 207, 210` (`5.15–13.37s`)

All three bursts occurred right after sequential reads passed the `16 MiB` Header Cache boundary and hit live Telegram DC=5 RPCs during the degradation window.
