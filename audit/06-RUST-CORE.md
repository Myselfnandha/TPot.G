# Rust Core & Native JNI Audit

- **Crates Audited**: `rust_core/` (`tg-rust-core`), `tg_core_common/`, `android/tg_core_rust/`
- **Evidence**: E2 (Static) + E3 (Executed `cargo test --locked --quiet`, `cargo fmt --check`)

## Test Results
- `rust_core`: `cargo test --locked --quiet` → **PASS** (19 passed, 0 failed, 2.10s)
- `tg_core_common`: `cargo test --locked --quiet` → **PASS** (1 passed, 0 failed, 0.00s)
- `rust_core`: `cargo fmt --check` → **FAIL** (formatting diffs in `rust_core/src/stream.rs:721` and `:1385`)

## `unwrap()` / `expect()` Production Safety Audit (Revises F-004)
- `rust_core/src/main.rs`: Lines 947, 963, 968 are fail-fast **startup** `.expect()` calls (`TG_RUST_CORE_AUTH_TOKEN`, `TcpListener::bind`, `axum::serve`). Lines 1079–1091 are `#[cfg(test)]`.
- `rust_core/src/safety.rs`: Line 288 is in a test/invariant check.
- `rust_core/src/session.rs`: Lines 642–685 are in `#[cfg(test)]`.
- `rust_core/src/stream.rs`: Lines 1207–1351 are in `#[cfg(test)]`.
- **Verdict**: Zero panic-reachable runtime `.unwrap()` calls found in `rust_core/src/`.

## Android JNI Native Core (`android/tg_core_rust/src/lib.rs`)
- Zeroizes session key bytes (`zeroize_bytes`) on every error and success return path.
- Binds strictly to ephemeral loopback `127.0.0.1:0`.
- Uses graceful Tokio shutdown (`shutdown_all` + `shutdown_timeout(2s)`).
- Recovers cleanly from poisoned mutexes via `unwrap_or_else(|e| e.into_inner())`.
