# Architecture Comparison & Shared Rust Extraction Plan

## 1. Current vs Target Architecture

```mermaid
flowchart TB
    subgraph Current["Current (Drifted Rust Cores)"]
        D_RUST["rust_core/src (3,604 LOC)\nNo runner recovery\nUnbounded Express cooldown\nNo auto file_ref refresh"]
        A_RUST["android/tg_core_rust/src (9,825 LOC)\nLaneRecoveryState\nBoundedLruMap\nEXPRESS_MAX_COOLDOWN_SLEEP=2s\nAuto file_ref refresh"]
        COMMON_NOW["tg_core_common (128 LOC)\nTokenBucket + extract_flood_wait_secs"]
        D_RUST --> COMMON_NOW
        A_RUST --> COMMON_NOW
    end

    subgraph Target["Target (Unified Shared Media Core)"]
        SHARED["tg_core_common (expanded)\nDcAuthState singleflight\nGeneration-tagged InFlightGuard\nLane-aware coalescing key\nBoundedLruMap\nLaneRecoveryState\nEXPRESS_MAX_COOLDOWN_SLEEP"]
        D_THIN["rust_core (thin Axum IPC server)"]
        A_THIN["android/tg_core_rust (thin JNI + FileSession)"]
        D_THIN --> SHARED
        A_THIN --> SHARED
    end
```

## 2. Module Ownership & Extraction Map
| Component | Keep In | Rationale |
| :--- | :--- | :--- |
| `DcAuthState` singleflight + backoff | **`tg_core_common`** | Eliminates duplicated DC auth logic and prevents drift. |
| `InFlightGuard` (generation-tagged + lane-aware) | **`tg_core_common`** | Fixes **F-011** on desktop and shares exact cancellation semantics with Android. |
| `BoundedLruMap` | **`tg_core_common`** | Fixes unbounded semaphore/auth maps in desktop `rust_core`. |
| `LaneRecoveryState` + `recover_dead_lanes()` | **`tg_core_common`** | Brings self-healing `SenderPoolRunner` recovery to desktop. |
| `EXPRESS_MAX_COOLDOWN_SLEEP` (2s cap) | **`tg_core_common`** | Prevents bulk `FLOOD_WAIT` from stalling Express seeks on desktop. |
| `SqliteSession` / Axum HTTP server | **`rust_core`** | Platform-specific desktop/server persistence and IPC. |
| Encrypted `FileSession` / JNI bridge | **`android/tg_core_rust`** | Platform-specific Android storage and Kotlin ABI. |

## 3. Migration Sequence & Rollback Strategy
1. Extract pure types (`BoundedLruMap`, `is_runner_dropped_error`, `EXPRESS_MAX_COOLDOWN_SLEEP`) first — zero behavior change, unit-tested in `tg_core_common`.
2. Switch `rust_core` to consume shared `InFlightGuard` with lane-aware key (**F-011**).
3. Switch `rust_core` to `LaneRecoveryState` and bounded semaphore maps.
4. Keep each step behind feature-equivalent Cargo unit tests; rollback is a single git revert per step with zero DB schema impact.
