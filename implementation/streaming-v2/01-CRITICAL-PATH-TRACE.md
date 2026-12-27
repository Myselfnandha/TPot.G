# 01 — Critical Path Trace (Cold MKV Open)

## Overview
Full end-to-end critical path captured from live `journalctl --user -u tg-power-suite.service` (`-o short-precise`) on `2026-12-26T19:17:20`–`19:17:50` IST (`active_accounts=1`, Rust-only VLC playback, `TPOTG_ADAPTIVE_STREAMING=1`, `TPOTG_ADAPTIVE_TIMEOUT=1`).

No chat IDs, message IDs, tokens, or signed URLs are included.

## 1. Foreign DC=4 Trace — *Celebrity Master Chef (2026) S01 EP38 TRUE.mkv* (`817,617,544 B` / `779.74 MiB`)

| Stage | Timestamp (IST) | Delta from Req #1 | Duration | Evidence / Notes |
| --- | --- | ---: | ---: | --- |
| Request #1 (`Range=bytes=0-`) | `19:17:20.539788` | `0.0 ms` | — | Unbounded GET (`779.74 MiB`) from `VLC/3.0.24` |
| HTTP 206 headers flushed | `19:17:20.541409` | `+1.6 ms` | `1.6 ms` | FastAPI/Starlette immediate response |
| Media resolve + Rust readiness | `19:17:20.776621` | `+236.8 ms` | `235.2 ms` | `stream_engine` starts range: `total_chunks=1560`, `DC=4` |
| **Hidden DC=4 auth + pre-wire gap** | `19:17:20.776621` → `19:17:25.720` | `+5,180 ms` | **`~4,943 ms`** | `ensure_dc_authed(DC=4)` ran *before* `t_wire_start` reset (now instrumented as `t_dc_auth_ms`) |
| First RPC (`chunk 0`, `512 KiB`) | `19:17:25.720` → `19:17:30.672` | `+10,132 ms` | **`4,952.3 ms`** | `[queue=0.2ms, rate=0.0ms, lease=0.0ms, wire=4952.3ms (Rust=4952.3ms/Py=0.0ms), src=Rust, gen=0]` |
| First byte yielded to VLC | `19:17:30.671898` | `+10,132 ms` | — | Log reports `10.234s (TTFB)` from admission (`t_admission`) |
| Progress #1 (`Del: 1`) | `19:17:30.687240` | `+10,147 ms` | — | `StreamWire(delta): Rust=+2 (+1.00MB)` (2 RPCs already completed) |
| Request #2 (tail Cues `bytes=817543708-`, `73,836 B`) | `19:17:34.818688` | `+14,279 ms` | — | VLC parses EBML header and seeks to tail index |
| Tail served & Req #1 cancelled | `19:17:36.449258` | `+15,909 ms` | `1,630.6 ms` | Stream #1 cancelled after delivering `1,572,864 B` (`1.50 MiB`) |
| Request #3 (`Range=bytes=140-`) | `19:17:36.518221` | `+15,978 ms` | `8.3 ms` | Instant RAM hits for chunks `0, 1, 2` (`0ms` wire) |
| Request #5 (`Range=bytes=191421-`) | `19:17:36.557136` | `+16,017 ms` | — | Cluster 0 playback start |

### Key Finding on DC=4
`TTFB (10,234 ms) - Rust wire (4,952.3 ms) = 5,281.7 ms` of **unattributed pre-wire latency**. Inspecting `backend/app/services/stream_engine.py` showed `t_wire_start = time.monotonic()` was reset immediately *after* `await rust_bridge.ensure_dc_authed(...)` returned, hiding cross-DC authorization latency from telemetry. The same pattern reproduced in the interleaved live benchmark (`Config B` CMC: `ttfb=7,450 ms`, `rust_wire=3,888.7 ms`, `non_wire_overhead=3,561.3 ms`).

## 2. Home DC=5 Trace — *ONLYHD4U The Court S01E56 War.mkv* (`644,554,120 B` / `614.69 MiB`)

| Stage | Timestamp (IST) | Delta from Req #1 | Duration | Evidence / Notes |
| --- | --- | ---: | ---: | --- |
| Request #1 (`Range=bytes=0-`) | `19:17:48.006` | `0.0 ms` | — | Unbounded GET (`614.69 MiB`) from `VLC/3.0.24` |
| HTTP 206 headers flushed | `19:17:48.006943` | `+0.9 ms` | `0.9 ms` | Immediate response |
| Media resolve + Rust readiness | `19:17:48.250701` | `+244.7 ms` | `243.8 ms` | `total_chunks=1230`, `DC=5` (home DC, pre-authed) |
| First RPC (`chunk 0`, `512 KiB`) | `19:17:48.251` → `19:17:49.529` | `+1,523 ms` | `1,269.7 ms` | `[queue=0.1ms, rate=0.0ms, lease=0.0ms, wire=1269.7ms (Rust=1269.7ms/Py=0.0ms), src=Rust, gen=0]` |
| First byte yielded to VLC | `19:17:49.528818` | `+1,523 ms` | — | Log reports `1.619s (TTFB)` (`non_wire_overhead = 349.3 ms`) |
| Request #2 (tail Cues `bytes=644529033-`, `25,087 B`) | `19:17:50.038125` | `+2,032 ms` | — | Fired `509 ms` after Chunk 1 arrived |
| Tail served & Req #1 cancelled | `19:17:50.768924` | `+2,763 ms` | `730.8 ms` | Stream #1 cancelled after delivering **`7,864,320 B` (`7.50 MiB`, 15 chunks)** |
| Request #3 (`Range=bytes=107-`) | `19:17:50.803643` | `+2,798 ms` | `8.0 ms` | Instant RAM hits for chunks `0..7+` (`0ms` wire) |

## 3. Pipeline Stage Summary

```mermaid
flowchart LR
    A["HTTP GET Range=bytes=0- (0ms)"] --> B["Auth + Media Resolve (~240ms)"]
    B --> C{"DC Authed?"}
    C -- "No (DC=4 cold)" --> D["ensure_dc_authed (3.5-5.3s hidden)"]
    C -- "Yes (DC=5 home)" --> E["Rust First RPC (1.27s DC5 / 3.9-4.9s DC4)"]
    D --> E
    E --> F["First Byte to VLC"]
    F --> G["MKV Tail Cues Probe (500ms-4.1s later)"]
    G --> H["Req #1 Cancelled (1.5-11.5 MiB wasted)"]
    H --> I["Header Re-open (RAM Hit ~8ms) -> Cluster 0"]
```
