# TPot.G Streaming Benchmark (control_v2_postpatch)

- Run ID: `control_v2_postpatch-20261226T140345Z`
- Timestamp (UTC): `2026-12-26T14:03:53Z`
- Iterations: `3`
- Delivered throughput (MB/s): median `34.467`, max `49.08` (`n=9`)

| Metric | n | Min (ms) | Median (ms) | P95 (ms) | Max (ms) |
| --- | ---: | ---: | ---: | ---: | ---: |
| `live_initial_ttfb` | 3 | 9.9 | 11.04 | 22.05 | 22.05 |
| `live_forward_seek_ttfb` | 3 | 9.46 | 10.56 | 1175.82 | 1175.82 |
| `live_backward_seek_ttfb` | 3 | 7.65 | 7.87 | 24.96 | 24.96 |
| `live_rapid_seek_ttfb` | 9 | 9.25 | 11.07 | 1339.46 | 1339.46 |
