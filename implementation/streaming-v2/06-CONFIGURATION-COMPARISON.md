# 06 — Configuration Comparison (A/B/C/D & Tuned)

## Why Config B (`7.67s`) Previously Beat Config D (`12.72s`) and Tuned (`16.55s`)
**Live Telegram RTT variance** — not `TPOTG_ADAPTIVE_TIMEOUT` or `TPOTG_ADAPTIVE_STREAMING`.
- In Round 1 of the randomized interleaved same-file benchmark (`raw-results.json`), even *home* `DC=5` EWMA RTT swung **4.3×** (`325.7 ms` in C → `1,389.6 ms` in D), shifting cold `libVLC` `2.54s → 9.81s` and sustained throughput `4.145 → 0.165 MB/s`.
- When `DC=4` RTT climbed from `1,539 ms` (prior run) to `2,536 ms` (interleaved run), **Config B (`1/0`)** slowed from `7.67s` to **`12.13s`**, matching prior Config D's `12.72s` at `2,346 ms` RTT.

## Selected Default: Config D (`1/1`) + Bounded Feedback Controller
- `TPOTG_ADAPTIVE_STREAMING=1`: conservative startup ramp, scales `fb_single_cap` (`4–8`) only after `next_to_deliver >= 4` with hysteresis and congestion backoff.
- `TPOTG_ADAPTIVE_TIMEOUT=1`: keeps Python request timeout (`12–22s` head / `16–24s` media player) strictly above Rust's EWMA-scaled Express budget, preventing premature `8.0s` aborts during `10–18.5s` `DC=4` spikes.

Full tables: [03-DC4-RTT-VARIANCE-ANALYSIS.md](file:///home/nandha/Desktop/desktop/TG_TOOL/implementation/streaming-v2/03-DC4-RTT-VARIANCE-ANALYSIS.md), [04-INTERLEAVED-AB-BENCHMARK.md](file:///home/nandha/Desktop/desktop/TG_TOOL/implementation/streaming-v2/04-INTERLEAVED-AB-BENCHMARK.md), [08-RECOMMENDED-CONFIGURATION.md](file:///home/nandha/Desktop/desktop/TG_TOOL/implementation/streaming-v2/08-RECOMMENDED-CONFIGURATION.md).
