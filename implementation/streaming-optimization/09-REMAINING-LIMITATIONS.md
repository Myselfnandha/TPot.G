# 09 — Remaining Limitations & External Blockers

1. **Foreign-DC Physics (Single Account):**
   - Celebrity MasterChef resides on foreign `DC=4` while the user's account home is `DC=5`. Single-account chunk RTT was measured at `~2,906.8 ms` per 512 KiB chunk (`0.33 MB/s` cold wire speed). Adaptive pipelining and timeouts reduce wasted retries and increase concurrency up to `10` in-flight chunks, but cannot lower Telegram's underlying cross-DC network RTT.
2. **Post-Restart Live Re-Benchmark Pending Service Restart:**
   - Rebuilt `tg-rust-core` binary and updated `rust_bridge.py` / `stream_engine.py` are not yet active in the currently running systemd services (`tg-rust-core.service` PID `302199`, `tg-power-suite.service` PID `279026`). A restart is needed before capturing live post-optimization DC4/DC5 deltas.
3. **30-Minute Continuous Playback & Fault-Injection Matrix:**
   - Not executed in this autonomous session due to live-runtime duration/network constraints. Recommended via `scripts/bench_streaming_vlc.py` after restart.
4. **Authenticated `libVLC` Probe on Protected Streams:**
   - `scripts/bench_streaming_vlc.py` supports `TPOTG_BENCH_STREAM_TOKEN` (`?st=`) safely without logging credentials; direct authenticated `libVLC` profiling of Celebrity MasterChef requires running with that env var against the live backend.
5. **Untouched Concurrent External WIP:**
   - `backend/app/routes/series_tracker.py`, `backend/app/services/series_tracker.py`, `backend/app/services/show_bot_discovery.py`, `backend/tests/test_show_bot_discovery.py`, `frontend/src/components/SeriesWatchlistPanel.tsx`, `frontend/src/services/api.ts`, and `frontend/src/types/index.ts` were intentionally left unmodified.
