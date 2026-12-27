# 08 — Recommended Configuration

All flags default to safe, generic, adaptive settings requiring no DC-specific or filename-specific overrides.

| Environment Variable | Default | Purpose | Rollback Setting |
| --- | --- | --- | --- |
| `TPOTG_ADAPTIVE_STREAMING` | `1` | Enables single-account high-RTT (`>1.0s`) pipelining scale-up up to `min(10, 6 + int(avg_lat))` when not cooling down | `0` (reverts to fixed cap `6`) |
| `TPOTG_ADAPTIVE_TIMEOUT` | `1` | Enables per-DC EWMA-scaled RPC timeouts (Express `10–20s`, Bulk `20–35s`) | `0` (reverts to fixed `10s / 20s`) |
| `DEPLOYMENT_PROFILE` | unset | Set to `render_free` on memory-constrained hosts to lower cache (`48` entries) and concurrency limits | unset |
| `TPOTG_BENCH_AUTH_TOKEN` | unset | Bearer token for authenticated live HTTP probes in `scripts/bench_streaming_vlc.py` | N/A |
| `TPOTG_BENCH_STREAM_TOKEN` | unset | Optional `?st=` token for authenticated `libVLC` probes (never logged or saved) | N/A |

## Guardrails
- Keep `EXPRESS_MAX_COOLDOWN_SLEEP = 2s` fail-fast behavior intact on both Desktop and Android Rust cores.
- Do not increase `dyn_max_in_flight` beyond `10` for a single account without measuring `FLOOD_WAIT` rates on foreign DCs.
- Keep `ChunkRingCache` bounded (`256` × 512 KiB = 128 MiB max on desktop; `48` × 512 KiB = 24 MiB max on `render_free`).
