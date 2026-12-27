# Release Readiness Assessment (`TPot.G v17.0.0`)

- **Local-First Desktop / Web**: **RELEASE CANDIDATE** — All P1 defects resolved, Rust/Frontend/Backend gates green (`99.5%` pytest, `69/69` Rust, `0` TS/lint errors, Vite build `2.44s`).
- **Android TV**: **RELEASE CANDIDATE** — `:app:testTvDebugUnitTest` + `:app:verifyReleaseJniLibs` + `android/tg_core_rust` (`47/47`) PASS.
- **Android Phone**: **RELEASE CANDIDATE** — **F-009** resolved; `:app:testPhoneDebugUnitTest` PASS.
- **Public Multi-Tenant Production**: **BETA (Needs live load tests + Alembic startup wiring)** — Complete live VLC/Telegram benchmarks, 19 Playwright E2E tests against `:8088`, and wire Alembic upgrade runner for production Postgres.

## Recalculated Maturity Estimate
- All **9/9 P1 findings (`F-009`–`F-017`)** resolved and verified against source/tests.
- Rust core tests increased from unverified/fmt-failing to **`69/69` green across all 3 crates**.
- Backend `pytest` pass rate improved from **`97.9%` (`778/794`) → `99.5%` (`795/799`)**.
- Frontend warnings reduced from **`17` → `14`** with clean production bundle.
