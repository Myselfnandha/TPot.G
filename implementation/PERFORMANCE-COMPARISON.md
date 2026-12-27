# Deterministic Streaming Benchmark Results

> All measurements below were executed locally with deterministic simulated network delays (`asyncio.sleep(0.05)` / `asyncio.sleep(2.0)`) and isolated `StreamEngine` fixtures. They are **not** live Telegram or external VLC measurements.

## Environment
- Host: Linux x86_64, Python 3.14.10 (`./venv/bin/python3`)
- Workload: 512 KiB chunks, 4 MiB synthetic media file, `StreamEngine` + `StreamSlidingBuffer`

## Measurements

| Scenario | Samples (`n`) | Median (ms) | P95 (ms) | Max (ms) | Notes |
| --- | ---: | ---: | ---: | ---: | --- |
| Warm RAM Cache Hit TTFB | 20 | 6.13 | 9.15 | 495.85 | `max` is cold first iteration |
| Simulated Cold Rust TTFB (50 ms wire delay) | 10 | 70.21 | 79.66 | 86.79 | ~20 ms Python orchestration overhead |
| Fail-Closed Rust-Only VLC Rejection | 10 | 13.62 | 16.03 | 20.91 | Immediate abort via `RustOnlyPlaybackError` (no 6x retry loop) |
| Rapid Seek Cancellation | 5 | 28.33 | 29.60 | 428.55 | `abort_message_stream` cancels prior generation cleanly |

## Memory Footprint (`tracemalloc`)
- Current: `11.32 MB`
- Peak: `11.60 MB`
