# 02 — Baseline Benchmarks (Measured vs. Simulated)

## Live Production Single-Account Baseline (2026-12-26)
Captured against `tg-rust-core.service` (PID `302199`, `active_accounts: 1`, `PyFallback: 0`, `chunks_timed_out: 0`, `chunks_failed: 0`).

### Daemon Aggregate (`/health`)
| Metric | Value |
| --- | ---: |
| `active_accounts` | `1` |
| `aimd_pacer_rate_mbs` | `25.5` MB/s |
| `chunks_requested` | `63` |
| `chunks_completed` | `36` |
| `chunks_cancelled` | `27` |
| `chunks_timed_out` | `0` |
| `chunks_failed` | `0` |
| `bytes_delivered` | `18,282,512` B |
| `avg_chunk_latency_ms` | `1,561.8` ms |
| `PyFallback` | `0` |

### Stress Workload: Celebrity MasterChef (Foreign `DC=4`, 779.7 MB MKV, 4053s)
- Account home DC: `DC=5`; storage DC: **`DC=4` (foreign)**.
- Average 512 KiB chunk latency: **`2,906.8 ms`**.
- Cold single-account player throughput: **`0.33 MB/s`** (`Rust=+5 (+2.50MB) / PyFallback=+0`).
- RAM prefix hit: `0 ms`.

### Control Workload: `ONLYHD4U The Court` (Home `DC=5`, 614.7 MB MKV, 1825s)
Source: `implementation/benchmarks/bench_live.json` (`n=5` iterations, `2026-12-26T13:20:47Z`).

| Metric | n | Median (ms) | P95 (ms) | Max (ms) |
| --- | ---: | ---: | ---: | ---: |
| `live_initial_ttfb` | 5 | `12.19` | `12.26` | `1,119.69` |
| `live_forward_seek_ttfb` | 5 | `12.08` | `12.60` | `401.94` |
| `live_backward_seek_ttfb` | 5 | `12.73` | `13.06` | `376.28` |
| `live_rapid_seek_ttfb` | 15 | `12.09` | `441.40` | `506.86` |

### Real `libVLC` 3.0.24 Lifecycle Events (Control `DC=5`)
| Lifecycle Event | Elapsed (ms) |
| --- | ---: |
| `init_ms` | `6.75` |
| `opening_ms` | `27.15` |
| `playing_ms` | `1,703.39` |
| `vout_ms` | `1,804.30` |
| `first_timeline_advance_ms` | `2,005.95` |

## Isolated Simulated Baseline (Post-Optimization Harness)
Source: `implementation/benchmarks/bench_simulated.json` (`run_id: simulated-20261226T133429Z`, `n=10`, nearest-rank P95, peak Python heap `11.55 MB`).

| Metric | n | Min (ms) | Median (ms) | P95 (ms) | Max (ms) |
| --- | ---: | ---: | ---: | ---: | ---: |
| `warm_ram_ttfb` | 10 | `6.05` | `7.47` | `571.49` | `571.49` |
| `cold_sim_50ms_ttfb` | 10 | `71.06` | `82.02` | `101.00` | `101.00` |
| `foreign_dc_sim_120ms_ttfb` | 5 | `144.98` | `154.58` | `173.62` | `173.62` |
| `fail_closed_vlc_reject` | 10 | `14.49` | `15.60` | `46.03` | `46.03` |
| `rapid_seek_cancel` | 5 | `15.25` | `30.26` | `474.08` | `474.08` |

> **Note:** The first sample in `warm_ram_ttfb` (`571.49 ms`) reflects one-time Python/module cold initialization inside the simulated harness; steady-state median is `7.47 ms`.
