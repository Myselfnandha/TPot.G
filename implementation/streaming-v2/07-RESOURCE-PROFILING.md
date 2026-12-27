# 07 — Resource Profiling (Memory, CPU, Cache & Telemetry)

## Desktop Rust Daemon (`tg-rust-core`) — Live Measured
- Idle RSS after restart: **`~1.0–1.9 MiB`** (`tg-rust-core`, `active_accounts: 1`).
- Active cache after CMC + Control live suite (`task-867`): **`33` entries / `16,709,648 B` (`~15.9 MiB`)**.
- Hard upper bounds: `256 × 512 KiB = 128 MiB` (desktop), `48 × 512 KiB = 24 MiB` (`render_free`).
- `cache_misses` counter verified **exact 1:1** (`chunks_requested: 56`, `cache_misses: 56`).
- Zero leaked in-flight tasks (`chunks_in_flight: 0`), zero timeouts, zero failed chunks, zero `flood_waits`.

## Benchmark Harness (`scripts/bench_streaming_vlc.py`) — Measured
- Simulated (`n=10`): Python heap current **`11.27 MB`**, peak **`11.55 MB`**.
- Live (`probe_check`): CPU user **`0.133s`**, sys **`0.009s`**, max RSS **`49.08 MB`**.

## Android TV Bounds
- `ExoPlayerEngine.kt` / `TvPlayerScreen.kt`: `DefaultLoadControl` capped at **`32 MiB`**.
- `LibMpvEngine.kt`: `48 MiB` forward + `24 MiB` back demuxer cache + `2 MiB` stream buffer.
- `android/tg_core_rust` `RamRingCache`: pinned pages capped at `MAX_PINNED_PAGES = 4` and `max_bytes / 4`.
- `AudioTrackPrefs`: bounded to `MAX_MEDIA_ENTRIES = 200` LRU entries.
