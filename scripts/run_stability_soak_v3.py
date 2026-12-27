#!/usr/bin/env python3
"""Streaming V3 stability, stress, and long-run soak harness.

Supports:
  - `--mode stress`: rapid seeks, alternating DC switching, prewarm cancellation storm,
                     and RSS/connection leak delta check.
  - `--mode soak`:   continuous paced streaming soak (default 1800s = 30m per workload).
  - `--mode all`:    runs stress followed by soak.

Never prints credentials, auth tokens, chat_ids, message_ids, or stream URLs.
"""

from __future__ import annotations

import argparse
import asyncio
import json
import os
import statistics
import subprocess
import sys
import time
from pathlib import Path
from typing import Any, Dict, List, Tuple

import httpx

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT / "scripts"))
from bench_streaming_vlc import _auto_discover_stream_path, _fetch_rust_health  # noqa: E402

OUT_PATH = ROOT / "implementation" / "streaming-v3" / "stability-results.json"


def _parse_chat_msg(stream_path: str) -> Tuple[str, str]:
    parts = [p for p in stream_path.strip("/").split("/") if p]
    if len(parts) < 3:
        raise RuntimeError("Unexpected stream path format")
    return parts[1], parts[2]


def _service_rss_kb(unit: str) -> int:
    try:
        out = subprocess.check_output(
            ["systemctl", "--user", "show", "-p", "MemoryCurrent", "--value", unit],
            text=True,
            timeout=5,
        ).strip()
        return int(out) // 1024 if out.isdigit() else -1
    except Exception:
        return -1


def _save(data: Dict[str, Any]) -> None:
    OUT_PATH.parent.mkdir(parents=True, exist_ok=True)
    OUT_PATH.write_text(json.dumps(data, indent=2), encoding="utf-8")


async def run_stress(
    client: httpx.AsyncClient,
    base_url: str,
    rust_health_url: str,
    workloads: List[Tuple[str, str]],
    headers: Dict[str, str],
) -> Dict[str, Any]:
    rust_before = _fetch_rust_health(rust_health_url)
    rss_before = {
        "rust_kb": _service_rss_kb("tg-rust-core.service"),
        "backend_kb": _service_rss_kb("tg-power-suite.service"),
    }

    # 1. Rapid prewarm cancellation storm (alternating workloads).
    prewarm_ok = 0
    prewarm_err = 0
    for i in range(12):
        _w, sp = workloads[i % len(workloads)]
        cid, mid = _parse_chat_msg(sp)
        url = f"{base_url.rstrip('/')}/api/media/prewarm/{cid}/{mid}?confidence=medium"
        try:
            r = await client.post(url, headers=headers, timeout=10.0)
            if r.status_code < 400:
                prewarm_ok += 1
            else:
                prewarm_err += 1
        except Exception:
            prewarm_err += 1

    # 2. Rapid consecutive seeks across both DCs (simulating user scrubbing + switching).
    seek_offsets = [0, 32 * 1024 * 1024, 96 * 1024 * 1024, 160 * 1024 * 1024, 64 * 1024 * 1024, 128 * 1024 * 1024]
    seek_latencies_ms: List[float] = []
    seek_errors = 0
    for i, off in enumerate(seek_offsets):
        w, sp = workloads[i % len(workloads)]
        surl = base_url.rstrip("/") + "/" + sp.lstrip("/")
        end = off + 262143
        req_h = {**headers, "User-Agent": "VLC/3.0.21 LibVLC/3.0.21", "Range": f"bytes={off}-{end}"}
        t0 = time.monotonic()
        try:
            async with client.stream("GET", surl, headers=req_h, timeout=30.0) as r:
                if r.status_code not in (200, 206):
                    seek_errors += 1
                    continue
                async for chunk in r.aiter_bytes(65536):
                    if chunk:
                        seek_latencies_ms.append(round((time.monotonic() - t0) * 1000.0, 2))
                        break
        except Exception:
            seek_errors += 1
        print(f"[stress] switch+seek {i+1}/{len(seek_offsets)} ({w} @{off // (1024*1024)}MiB)", flush=True)

    await asyncio.sleep(1.5)
    rust_after = _fetch_rust_health(rust_health_url)
    rss_after = {
        "rust_kb": _service_rss_kb("tg-rust-core.service"),
        "backend_kb": _service_rss_kb("tg-power-suite.service"),
    }

    return {
        "prewarm_storm_ok": prewarm_ok,
        "prewarm_storm_err": prewarm_err,
        "seek_count": len(seek_latencies_ms),
        "seek_errors": seek_errors,
        "seek_median_ms": round(statistics.median(seek_latencies_ms), 2) if seek_latencies_ms else 0.0,
        "seek_max_ms": round(max(seek_latencies_ms), 2) if seek_latencies_ms else 0.0,
        "seek_samples_ms": seek_latencies_ms,
        "rss_before_kb": rss_before,
        "rss_after_kb": rss_after,
        "rust_in_flight_after": int(rust_after.get("chunks_in_flight", -1)),
        "flood_waits_delta": sum(
            int((rust_after.get("dc_metrics") or {}).get(k, {}).get("flood_waits", 0))
            - int((rust_before.get("dc_metrics") or {}).get(k, {}).get("flood_waits", 0))
            for k in (rust_after.get("dc_metrics") or {})
        ),
        "timeouts_delta": int(rust_after.get("chunks_timed_out", 0)) - int(rust_before.get("chunks_timed_out", 0)),
    }


def _pct(values: List[float], p: float) -> float:
    if not values:
        return 0.0
    s = sorted(values)
    idx = max(0, min(len(s) - 1, int(p * len(s) + 0.999999) - 1))
    return round(s[idx], 2)


async def run_soak(
    client: httpx.AsyncClient,
    base_url: str,
    rust_health_url: str,
    workload: str,
    stream_path: str,
    duration_s: int,
    headers: Dict[str, str],
) -> Dict[str, Any]:
    surl = base_url.rstrip("/") + "/" + stream_path.lstrip("/")
    t_end = time.monotonic() + duration_s
    samples: List[Dict[str, Any]] = []
    offset = 0
    chunk_span = 512 * 1024  # 512 KiB per periodic playback read
    errors = 0
    stalls = 0
    total_bytes = 0
    rust_start = _fetch_rust_health(rust_health_url)

    while time.monotonic() < t_end:
        t0 = time.monotonic()
        req_h = {
            **headers,
            "User-Agent": "VLC/3.0.21 LibVLC/3.0.21",
            "Range": f"bytes={offset}-{offset + chunk_span - 1}",
        }
        got = 0
        try:
            async with client.stream("GET", surl, headers=req_h, timeout=45.0) as r:
                if r.status_code == 416:
                    # Only wrap to 0 on true EOF (416 Range Not Satisfiable).
                    offset = 0
                    await asyncio.sleep(0.5)
                    continue
                if r.status_code not in (200, 206):
                    # Preserve offset on transient error/timeout so we never mask stalls via Header Cache.
                    errors += 1
                    await asyncio.sleep(2.0)
                    continue
                async for b in r.aiter_bytes(65536):
                    got += len(b)
        except Exception:
            errors += 1
            await asyncio.sleep(2.0)
            continue

        elapsed_ms = (time.monotonic() - t0) * 1000.0
        total_bytes += got
        if elapsed_ms > 5000.0:
            stalls += 1
        offset += chunk_span
        if got < chunk_span:
            offset = 0
        samples.append({
            "t_utc": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime()),
            "offset": offset,
            "bytes": got,
            "elapsed_ms": round(elapsed_ms, 2),
            "rust_rss_kb": _service_rss_kb("tg-rust-core.service"),
            "backend_rss_kb": _service_rss_kb("tg-power-suite.service"),
        })
        print(
            f"[soak:{workload}] bytes={got} elapsed={elapsed_ms:.1f}ms "
            f"stalls={stalls} errors={errors} rust_rss={samples[-1]['rust_rss_kb']}KB",
            flush=True,
        )
        await asyncio.sleep(5.0)

    rust_end = _fetch_rust_health(rust_health_url)
    latencies = [s["elapsed_ms"] for s in samples]
    return {
        "workload": workload,
        "duration_s": duration_s,
        "reads": len(samples),
        "errors": errors,
        "stalls_over_5s": stalls,
        "total_bytes": total_bytes,
        "median_ms": round(statistics.median(latencies), 2) if latencies else 0.0,
        "p90_ms": _pct(latencies, 0.90),
        "p95_ms": _pct(latencies, 0.95),
        "p99_ms": _pct(latencies, 0.99),
        "max_ms": round(max(latencies), 2) if latencies else 0.0,
        "timeouts_delta": int(rust_end.get("chunks_timed_out", 0)) - int(rust_start.get("chunks_timed_out", 0)),
        "cache_entries_end": int(rust_end.get("cache_entries", -1)),
        "cache_bytes_end": int(rust_end.get("cache_bytes", -1)),
        "samples": samples,
    }


async def main_async(args: argparse.Namespace) -> int:
    headers: Dict[str, str] = {}
    token = os.getenv("TPOTG_BENCH_AUTH_TOKEN", "").strip()
    if token:
        headers["Authorization"] = f"Bearer {token}"

    workloads = [(w.strip(), _auto_discover_stream_path(w.strip())) for w in args.workloads.split(",") if w.strip()]
    results: Dict[str, Any] = {
        "ts_utc": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime()),
        "mode": args.mode,
    }

    async with httpx.AsyncClient() as client:
        if args.mode in ("stress", "all"):
            results["stress"] = await run_stress(client, args.base_url, args.rust_health_url, workloads, headers)
            _save(results)
        if args.mode in ("soak", "all"):
            results["soak"] = {}
            for w, sp in workloads:
                results["soak"][w] = await run_soak(
                    client, args.base_url, args.rust_health_url, w, sp, args.duration_s, headers
                )
                _save(results)

    print(f"[stability] COMPLETE. Saved to {OUT_PATH}")
    return 0


def main() -> int:
    parser = argparse.ArgumentParser(description="Streaming V3 stability and soak harness")
    parser.add_argument("--base-url", default="http://127.0.0.1:8088")
    parser.add_argument("--rust-health-url", default="http://127.0.0.1:8099/health")
    parser.add_argument("--workloads", default="cmc,control")
    parser.add_argument("--mode", choices=["stress", "soak", "all"], default="stress")
    parser.add_argument("--duration-s", type=int, default=1800)
    args = parser.parse_args()
    return asyncio.run(main_async(args))


if __name__ == "__main__":
    raise SystemExit(main())
