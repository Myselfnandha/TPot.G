# Engineering Maturity Scorecard (`TPot.G v17.0.0`)

Formula: `Normalized Score = 100 × sum(weight × score / 5) ÷ sum(scored applicable weights)`

| Category | Weight | Score (0–5) | Weighted Points (`w × s / 5`) | Evidence Basis |
| :--- | ---: | ---: | ---: | :--- |
| Product completeness | 10 | 3.5 | 7.0 | Feature matrix; `Releases` & `SnifferView` bugs |
| Architecture & system design | 10 | 3.5 | 7.0 | Strong split; desktop/Android Rust drift (`F-024`) |
| Code quality & maintainability | 8 | 3.0 | 4.8 | Clean ruff/tsc; monolithic views & `except Exception` |
| Functional correctness | 10 | 3.0 | 6.0 | 778/794 pytest, 20/20 Rust, Gradle pass; 9 P1s |
| Performance & scalability | 7 | 3.0 | 4.2 | Static bottlenecks (`F-011`, `F-026`); live bench blocked |
| Security & privacy | 10 | 4.0 | 8.0 | Strong loopback/AES-GCM/redaction; minor route auth gaps |
| Reliability & recovery | 8 | 3.0 | 4.8 | `QueueManager` death (`F-013`), `RustBridge` spawn (`F-014`) |
| Data integrity & storage | 7 | 3.5 | 4.9 | SQLite WAL/FK; runtime `create_all()` (`F-023`) |
| UI/UX & accessibility | 5 | 3.5 | 3.5 | Clean TV D-pad/focus; minor a11y & Sniffer issues |
| Testing & validation | 8 | 3.5 | 5.6 | Broad automated suites; 16 pytest fail (8 `Query(None)`) |
| Infrastructure & deployment | 3 | 3.5 | 2.1 | 5 CI workflows + packaging; `updater.py` guard missing |
| Documentation & observability | 3 | 3.0 | 1.8 | Version/docstring drift (`2.0.0` vs `17.0.0`) |
| Cost & sustainability | 2 | 4.5 | 1.8 | Local-first ₹0 core |
| **AI & intelligence** | 5 | *N/A* | — | Not applicable to TPot.G |
| **Automation & autonomous ops** | 4 | *N/A* | — | Not applicable to TPot.G |
| **TOTAL (Applicable)** | **91** | — | **61.5** | **Normalized: `100 × 61.5 / 91 = 67.6 / 100`** |

*(Corrected from preliminary `67.3` to exact `67.6 / 100`.)*

## Readiness Verdicts
- **Local-First Desktop / Web**: **BETA / RELEASE CANDIDATE** (fix P1s first)
- **Android TV**: **RELEASE CANDIDATE** (`testTvDebugUnitTest` + `verifyReleaseJniLibs` passed)
- **Android Phone**: **BETA** (blocked by **F-009**)
- **Public Multi-Tenant Production**: **NOT READY** (needs P1s + Alembic migrations + live load benchmarks)
