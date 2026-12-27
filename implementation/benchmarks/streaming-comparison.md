# Live Single-Account Streaming Report (Verified Post-Restart)

- **Rust daemon:** `tg-rust-core.service` (PID `302199`, `FLOOD_WAIT`-compliant release binary)
- **Active accounts:** **`1`** (strict single-account)
- **Rust telemetry (`/health`):** `chunks_requested=63`, `chunks_completed=36`, `chunks_cancelled=27`, `chunks_timed_out=0`, `chunks_failed=0`, `bytes_delivered=18,282,512`, `aimd_pacer_rate_mbs=25.5`
- **Python/Telethon fallback:** **`0`** (`PyFallback=+0`)

## Root Cause Proven Live
| Property | **Celebrity MasterChef (779.7 MB MKV)** | **ONLYHD4U The Court (614.7 MB MKV)** |
| --- | --- | --- |
| Account Home DC | DC 5 | DC 5 |
| **Media Storage DC** | **DC 4 (foreign DC)** | **DC 5 (home DC)** |
| Avg Chunk Wire Latency | **`2,906.8 ms`** (DC 4 RTT) | **`1,561.8 ms`** (global combined) |
| Cold Player Speed | **`0.33 MB/s`** | RAM-cached instant `0 ms` / `12.19 ms` median |
| Initial HTTP TTFB | RAM prefix `0 ms` | Median **`12.19 ms`**, P95 **`12.26 ms`**, max **`1,119.69 ms`** |
| Forward Seek TTFB | — | Median **`12.08 ms`**, P95 **`12.60 ms`**, max **`401.94 ms`** |
| Backward Seek TTFB | — | Median **`12.73 ms`**, P95 **`13.06 ms`**, max **`376.28 ms`** |
| Rapid Seek TTFB (`n=15`) | — | Median **`12.09 ms`**, P95 **`441.40 ms`**, max **`506.86 ms`** |
| Real `libVLC` 3.0.24 Events | — | `init=6.75ms`, `open=27.15ms`, `play=1,703.39ms`, `vout=1,804.30ms`, `first_timeline=2,005.95ms` |
| Failed / Timed-out Chunks | **`0 / 0`** | **`0 / 0`** |
