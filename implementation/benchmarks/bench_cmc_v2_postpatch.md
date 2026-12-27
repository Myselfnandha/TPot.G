# TPot.G Streaming Benchmark (cmc_v2_postpatch)

- Run ID: `cmc_v2_postpatch-20261226T140330Z`
- Timestamp (UTC): `2026-12-26T14:03:45Z`
- Iterations: `3`
- Delivered throughput (MB/s): median `39.442`, max `51.472` (`n=9`)

| Metric | n | Min (ms) | Median (ms) | P95 (ms) | Max (ms) |
| --- | ---: | ---: | ---: | ---: | ---: |
| `live_initial_ttfb` | 3 | 9.4 | 13.08 | 24.08 | 24.08 |
| `live_forward_seek_ttfb` | 3 | 6.42 | 6.54 | 602.11 | 602.11 |
| `live_backward_seek_ttfb` | 3 | 6.72 | 7.65 | 607.39 | 607.39 |
| `live_rapid_seek_ttfb` | 9 | 7.61 | 13.08 | 718.0 | 718.0 |
