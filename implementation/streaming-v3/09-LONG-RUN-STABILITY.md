# 09 — Long-Run Stability Status

## Status: `PENDING` (Soak & Fault Injection) / `VERIFIED` (Unit & Regression Suites)
- Verified:
  - `rust_core`: `23/23` tests, `0` clippy warnings, release binary deployed & SHA256 verified.
  - `android/tg_core_rust`: `49/49` tests, `0` clippy warnings.
  - Android Gradle: `54/54` TV, `54/54` Phone, `lintTvDebug` PASS.
  - Backend streaming regression: `43/43` passed + new `test_prewarm_confidence.py` (`3/3`).
  - Live restart recovery verified (`ready: true`, `active_accounts: 1` at `t=5s`).
- Pending:
  - 30-minute foreign-DC (`DC=4`) continuous playback soak.
  - 30-minute home-DC (`DC=5`) continuous playback soak.
  - Concurrent background download interference.
  - Isolated packet-loss & network slowdown simulation.
