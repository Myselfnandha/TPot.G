# TPot.G v17.0.0 — Executive Audit Summary

> **Scope Note**: The repository at `/home/nandha/Desktop/desktop/TG_TOOL` is **TPot.G v17.0.0** (a local-first Telegram media streaming, transfer, and cinema suite). No `USEF` files exist in this workspace; the appended USEF 2.0 directive does not match this repository. This audit evaluates TPot.G against the Universal Software Engineering Audit criteria.

- **Repository**: `/home/nandha/Desktop/desktop/TG_TOOL` (`main` @ `e8c872d`)
- **Working Tree**: Untracked `docs/audit/android-tv/emulator/benchmarks/`
- **Audit Mode**: Read-only (no application source code modified)
- **Date**: 2026-12-26

## A. Application Identity

TPot.G is a multi-platform, local-first Telegram media streaming, high-throughput transfer, and cinema suite combining:
- **`rust_core/` (`tg-rust-core`)**: Axum + `grammers` MTProto byte-range streaming & upload daemon (5 `.rs` files)
- **`tg_core_common/`**: Shared Rust crate for pacing/timing helpers
- **`backend/`**: FastAPI + Telethon + SQLAlchemy/SQLite control plane (94 `.py` files in `backend/app/`)
- **`frontend/`**: React 19 + TypeScript + Vite + Tailwind + ReUI web/desktop UI (68 `.ts`/`.tsx` files in `frontend/src/`)
- **`android/`**: Native Android Phone & Android TV (Leanback / Jetpack Compose) Kotlin clients + embedded `tg_core_rust` JNI crate
- **`workers/telemetry/`**: Optional Cloudflare Worker (`tpotg-telemetry`) with D1 database binding
- **`packaging/` & `.github/workflows/`**: Linux/macOS/Windows packaging and 5 CI workflows (`android.yml`, `checks.yml`, `desktop.yml`, `docker.yml`, `e2e-smoke.yml`)

## B. Verified Findings (Evidence-Based)

| ID | Severity | Evidence | Location | Finding |
| :--- | :--- | :--- | :--- | :--- |
| F-001 | P2 (MEDIUM) | E2 (Static) | `backend/app/config.py:29` | Environment variable `os.getenv("tpot.g_DATA_DIR", "")` uses a lowercase-dot name, which is invalid POSIX shell export syntax (likely an automated rename artifact from `TG_POWER_SUITE_DATA_DIR`). |
| F-002 | P2 (MEDIUM) | E3 (Executed) | `rust_core/src/stream.rs:721,1385` | `cargo fmt --check` fails in `rust_core/src/stream.rs` (formatting drift). |
| F-003 | P2 (MEDIUM) | E2 (Static) | `pyproject.toml:18-24`, `backend/app/` | Broad `except Exception` usage is widespread (`chats.py`: 51, `proxy_streaming.py`: 38, `main.py`: 30, `cinema_catalog.py`: 28, `config.py`: 23, `auth.py`: 23), and `pyproject.toml` suppresses `S110`, `BLE001`, and `S101` as legacy debt. |
| F-004 | P3 (LOW) | E2 (Static) | `rust_core/src/` | 13 lines contain `.unwrap()` (`session.rs`: 8, `main.rs`: 4, `stream.rs`: 1); should be audited to confirm none are in panic-reachable production paths outside `#[cfg(test)]`. |
| F-005 | P3 (LOW) | E3 (Executed) | `frontend/` | `oxlint` reports 16 warnings (0 errors) across 69 files. |

## C. Positive Engineering Evidence

- **Loopback & Capability Security** (`backend/app/auth.py`): Checks TCP peer + rejects proxy forwarding headers + validates `Host` against `ALLOWED_HOSTS` + disables loopback bypass when `MULTI_TENANT_STREAMING_ENABLED` or `BEHIND_REVERSE_PROXY` is enabled. Scoped `tvlan_*` device tokens restrict access to read/stream/playback/health routes.
- **Encryption at Rest** (`backend/app/security/encryption.py`): Uses AES-256-GCM with strict key parsing, conflict detection across key aliases, and a production gate requiring externally injected master keys.
- **Log Redaction** (`backend/app/main.py`): `SensitiveDataFilter` redacts tokens, bearer headers, cookies, and session strings before writing to rotating logs or console.
- **SQLite & PostgreSQL Hygiene** (`backend/app/db/session.py`): Enables `PRAGMA foreign_keys=ON`, `WAL`, `synchronous=NORMAL`, `busy_timeout=10000`, and normalizes `DATABASE_URL` for `asyncpg` / Neon PostgreSQL.
- **Clean Debt Markers**: Zero `TODO|FIXME|HACK|XXX` markers in `backend/app/` and `frontend/src/`.

## D. Executed Checks

| Check | Command | Result |
| :--- | :--- | :--- |
| Frontend typecheck & lint | `./node_modules/.bin/tsc -b --noEmit && npm run lint` | **PASS** (16 warnings, 0 errors, 69 files, 1.2s lint) |
| Rust format check | `cargo fmt --check` (in `rust_core/`) | **FAIL** (diff in `rust_core/src/stream.rs:721,1385`) |
| Backend lint | `ruff check backend/app` | **BLOCKED** (`ruff` not installed in `PATH`) |

## E. Engineering Verdict

**Architecture Verdict**: **KEEP & INCREMENTALLY REFACTOR** — The modular separation between `rust_core/` (MTProto data plane), `backend/` (FastAPI control plane), `frontend/` (React 19 UI), and `android/` (native Kotlin + JNI) is sound and well-matched to the local-first streaming use case.

**Prioritized Roadmap**:
1. **Phase A (Quick Fixes)**: Fix `tpot.g_DATA_DIR` env var name (with backward-compatible fallback), run `cargo fmt` on `rust_core/src/stream.rs`, and clean up the 16 frontend lint warnings.
2. **Phase B (Hardening)**: Incrementally narrow `except Exception` handlers in `chats.py`, `proxy_streaming.py`, and `main.py`; review the 13 `.unwrap()` sites in `rust_core/src/`.
3. **Phase C (Verification)**: Run full `cargo test --locked`, `pytest`, and Android Gradle checks in CI/local toolchain environments where `ruff`, `pytest`, and Android SDK are installed.
