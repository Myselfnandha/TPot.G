# Performance Baseline & Benchmark Protocol (`TPot.G v17.0.0`)

## 1. Executed Baselines (Local Machine, 2026-12-26)
| Metric | Workload | Measured Result |
| :--- | :--- | :--- |
| Backend Ruff lint | `backend/app` (94 `.py` files) | `98ms` (0 issues) |
| Frontend oxlint | `frontend/src` (69 files, 116 rules) | `1.2s` (0 errors, 16-17 warnings) |
| Rust unit tests | `rust_core` (19 tests) | `2.10s` |
| Shared Rust crate tests | `tg_core_common` (1 test) | `0.00s` |
| Full backend pytest | 794 executed (778 pass, 16 fail, 3 skip) | `1422.76s` (`23m42s`) |
| Android Phone/TV unit + JNI | 53 Gradle tasks | `72s` (`BUILD SUCCESSFUL`) |

## 2. Static Latency & Resource Bottlenecks Identified
1. **Priority-blind `in_flight` coalescing (`F-011`)**: Urgent Express seeks can wait up to 20s behind a Bulk `GetFile` RPC.
2. **Unbounded Express cooldown wait**: Desktop `safety.rs` sleeps unbounded on `account_cooldowns` even when `is_express == true`.
3. **O(N) `ChunkRingCache::get()` under exclusive write lock (`rust_core/src/stream.rs:84-94`)**: Linear `VecDeque::position` scan blocks concurrent cache readers.
4. **Loopback IPC per 512 KiB chunk**: JSON + base64 `file_reference_b64` serialization over `127.0.0.1:8099`.
5. **Global `chatSyncStore.ts` version counter (`F-026`)**: Cross-thread React re-render storms on every message event.

## 3. Blocked Runtime Benchmarks (`BLOCKED_WITH_REASON`)
Cold-start TTFB, warm/resume playback, 600s forward / 120s backward seek latency, rapid seek cancellation, and saturated multi-account transfer interference require a **live authorized Telegram session and external VLC runtime**. Do not fabricate timing numbers. Reproducible procedure:
1. Launch `tg-rust-core` + FastAPI with an authorized test session.
2. Capture `playback_diagnostics` timestamps for 5 trials each: cold unwatched, warm cached, resume, +600s seek, -120s seek, rapid 5x seeks.
3. Repeat with 8 concurrent Bulk 4 MiB fetches to quantify **F-011** Express seek stall.
4. Stop `tg-rust-core` and issue VLC `GET /dl/...` to verify fail-closed Rust-only behavior after fixing **F-010**.
