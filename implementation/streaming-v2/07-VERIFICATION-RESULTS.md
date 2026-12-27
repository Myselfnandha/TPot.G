# 07 — Verification Results

## Executed Automated Verification (Passed)

| Check | Command | Result |
| --- | --- | --- |
| Backend streaming unit/integration tests | `venv/bin/python -m pytest backend/tests/test_stream_engine_fixes.py backend/tests/test_stream_engine_unified.py backend/tests/test_stream_engine_verification.py backend/tests/test_stream_buffer.py backend/tests/test_stream_cache.py backend/tests/test_stream_cache_isolation.py -q` | **`43 passed in 9.19s`** |
| Backend lint check | `venv/bin/python -m ruff check backend/app/services/stream_engine.py` | **`All checks passed!`** |
| Drop-in cleanup verification | `ls -la /run/user/1001/systemd/user/*.d/` | **Clean (0 lingering `.conf` files)** |

## Prior Baseline Verification Referenced (Unchanged Rust Core)
Because `rust_core/src/stream.rs` was **not modified** in streaming-v2, the prior release-build verification from `implementation/streaming-optimization/results.json` remains current:
- `rust_core`: `fmt + clippy -D warnings + 23/23 tests + release build` (`SHA256: cc892262454b1ff34e7850078519e88bc1de1cc421ad759c2375b24d1bfcbfe9`)

## Unexecuted Verification Items (Explicitly Not Claimed)
- **Live post-patch re-benchmark** of `stream_engine.py` (awaiting service session SQLite lock clearance after rapid benchmark restarts)
- **Round 2** of the interleaved A/B/C/D benchmark (`n=2` per cell)
- **30-minute continuous soak test** (memory/RSS drift, FD count, sustained cross-DC reconnect stability)
