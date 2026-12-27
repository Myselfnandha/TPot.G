#!/usr/bin/env python3
"""Controlled A/B live single-account streaming benchmark for TPot.G.

Tests 4 configurations against live systemd user services:
  A: TPOTG_ADAPTIVE_STREAMING=0, TPOTG_ADAPTIVE_TIMEOUT=0
  B: TPOTG_ADAPTIVE_STREAMING=1, TPOTG_ADAPTIVE_TIMEOUT=0
  C: TPOTG_ADAPTIVE_STREAMING=0, TPOTG_ADAPTIVE_TIMEOUT=1
  D: TPOTG_ADAPTIVE_STREAMING=1, TPOTG_ADAPTIVE_TIMEOUT=1

Uses temporary runtime drop-ins under /run/user/<uid>/systemd/user/ and always
cleans them up in finally:. Never logs URLs, chat_id, message_id, or tokens.
"""

from __future__ import annotations

import asyncio
import json
import math
import os
import sqlite3
import statistics
import subprocess
import sys
import time
from pathlib import Path
from typing import Any, Dict, List, Tuple
from urllib.parse import quote

import httpx

ROOT = Path(__file__).resolve().parents[1]
if str(ROOT / "scripts") not in sys.path:
    sys.path.insert(0, str(ROOT / "scripts"))

import bench_streaming_vlc as bsv

BASE_URL = "http://127.0.0.1:8088"
RUST_HEALTH_URL = "http://127.0.0.1:8099/health"
HEADERS = {"User-Agent": "VLC/3.0.21 LibVLC/3.0.21"}

CONFIGS = [
    ("A", "0", "0"),
    ("B", "1", "0"),
    ("C", "0", "1"),
    ("D", "1", "1"),
]

# 4 MiB sustained uncached window exercises pipelining concurrency (8 x 512 KiB chunks).
SUSTAINED_BYTES = 4 * 1024 * 1024
CHUNK_BYTES = 512 * 1024


def _run_dir() -> Path:
    return Path(f"/run/user/{os.getuid()}/systemd/user")


def _dropin_paths() -> Tuple[Path, Path]:
    base = _run_dir()
    return (
        base / "tg-rust-core.service.d" / "99-ab-bench.conf",
        base / "tg-power-suite.service.d" / "99-ab-bench.conf",
    )


def _apply_config(adaptive_streaming: str, adaptive_timeout: str) -> Dict[str, Any]:
    rust_conf, py_conf = _dropin_paths()
    rust_conf.parent.mkdir(parents=True, exist_ok=True)
    py_conf.parent.mkdir(parents=True, exist_ok=True)
    rust_conf.write_text(f"[Service]\nEnvironment=TPOTG_ADAPTIVE_TIMEOUT={adaptive_timeout}\n", encoding="utf-8")
    py_conf.write_text(
        f"[Service]\nEnvironment=TPOTG_ADAPTIVE_STREAMING={adaptive_streaming}\nEnvironment=TPOTG_ADAPTIVE_TIMEOUT={adaptive_timeout}\n",
        encoding="utf-8",
    )
    subprocess.run(["systemctl", "--user", "daemon-reload"], check=True)
    subprocess.run(["systemctl", "--user", "restart", "tg-rust-core.service", "tg-power-suite.service"], check=True)

    # Wait for streaming readiness
    health: Dict[str, Any] = {}
    deadline = time.monotonic() + 30.0
    while time.monotonic() < deadline:
        try:
            r = httpx.get(RUST_HEALTH_URL, timeout=2.0)
            if r.status_code == 200:
                h = r.json()
                if h.get("ready") and int(h.get("active_accounts", 0)) == 1:
                    health = h
                    break
        except Exception:
            pass
        time.sleep(0.5)
    if not health:
        raise RuntimeError("Timed out waiting for tg-rust-core ready=true with active_accounts=1")

    # Verify env flag on running Python service
    py_pid = subprocess.check_output(
        ["systemctl", "--user", "show", "-p", "MainPID", "--value", "tg-power-suite.service"],
        text=True,
    ).strip()
    env_raw = Path(f"/proc/{py_pid}/environ").read_bytes().decode("utf-8", errors="ignore")
    env_map = dict(item.split("=", 1) for item in env_raw.split("\0") if "=" in item)
    py_flag = env_map.get("TPOTG_ADAPTIVE_STREAMING", "UNSET")
    rust_flag = bool(health.get("adaptive_timeout_enabled"))

    expected_rust = adaptive_timeout == "1"
    if rust_flag != expected_rust or py_flag != adaptive_streaming:
        raise RuntimeError(
            f"Flag verification failed: expected py={adaptive_streaming}/rust={expected_rust}, got py={py_flag}/rust={rust_flag}"
        )
    return {
        "py_pid": int(py_pid),
        "py_adaptive_streaming": py_flag,
        "rust_adaptive_timeout": rust_flag,
        "active_accounts": int(health.get("active_accounts", 0)),
    }


def _cleanup_dropins() -> None:
    for p in _dropin_paths():
        try:
            if p.exists():
                p.unlink()
        except Exception:
            pass
    subprocess.run(["systemctl", "--user", "daemon-reload"], check=False)
    subprocess.run(["systemctl", "--user", "restart", "tg-rust-core.service", "tg-power-suite.service"], check=False)


def _discover_workloads(target: str, count: int = 4) -> List[Tuple[str, int]]:
    db = ROOT / "backend" / "data" / "history.db"
    conn = sqlite3.connect(f"file:{db}?mode=ro", uri=True)
    rows = conn.execute("SELECT chat_id, videos_json FROM cinema_videos_cache").fetchall()
    conn.close()
    seen = set()
    found: List[Tuple[str, int]] = []
    for cid, vj in rows:
        try:
            vids = json.loads(vj)
        except Exception:
            continue
        for v in vids:
            fn = str(v.get("filename") or "")
            sz = int(v.get("file_size") or v.get("size") or 0)
            mid = v.get("message_id") or v.get("id")
            if not mid or (str(cid), int(mid)) in seen:
                continue
            fn_l = fn.lower()
            ok = (
                (target == "cmc" and "celebrity master chef" in fn_l and 600 * 1024 * 1024 < sz < 950 * 1024 * 1024)
                or (target == "control" and "the court" in fn_l and 500 * 1024 * 1024 < sz < 800 * 1024 * 1024)
            )
            if ok:
                seen.add((str(cid), int(mid)))
                found.append((f"/dl/{quote(str(cid))}/{int(mid)}/{quote(fn)}", sz))
                if len(found) >= count:
                    return found
    return found


def _percentile(samples: List[float], p: float) -> float:
    if not samples:
        return 0.0
    s = sorted(samples)
    idx = max(0, min(len(s) - 1, math.ceil(len(s) * p) - 1))
    return round(s[idx], 2)


async def _measure_workload(
    workload: str,
    stream_path: str,
    file_size: int,
    base_offset_mb: int,
    seek_trials: int = 3,
) -> Dict[str, Any]:
    url = BASE_URL + stream_path
    h_before = bsv._fetch_rust_health(RUST_HEALTH_URL)

    # 1. Cold libVLC probe FIRST (never warmed by HTTP probes)
    libvlc_cold = bsv._probe_libvlc_events(url, timeout_s=20.0)

    h_after_vlc = bsv._fetch_rust_health(RUST_HEALTH_URL)

    # 2. Uncached 4 MiB sustained sequential stream (measures real pipelined throughput!)
    sustained_offset = min(file_size - SUSTAINED_BYTES - 1024 * 1024, base_offset_mb * 1024 * 1024)
    sustained_offset = max(CHUNK_BYTES * 4, (sustained_offset // CHUNK_BYTES) * CHUNK_BYTES)
    t_s0 = time.perf_counter()
    first_byte_ms = None
    total_got = 0
    async with httpx.AsyncClient(timeout=45.0) as client:
        async with client.stream(
            "GET",
            url,
            headers={**HEADERS, "Range": f"bytes={sustained_offset}-{sustained_offset + SUSTAINED_BYTES - 1}"},
        ) as resp:
            if resp.status_code not in (200, 206):
                raise RuntimeError(f"{workload} sustained HTTP {resp.status_code}")
            async for chunk in resp.aiter_bytes():
                if chunk:
                    if first_byte_ms is None:
                        first_byte_ms = (time.perf_counter() - t_s0) * 1000.0
                    total_got += len(chunk)
    sustained_s = max(0.001, time.perf_counter() - t_s0)
    sustained_mbs = (total_got / (1024 * 1024)) / sustained_s

    # 3. Seek matrix (+600s scaled, -120s scaled, rapid seeks) & warm head TTFB
    seek_fwd_ms: List[float] = []
    seek_back_ms: List[float] = []
    seek_rapid_ms: List[float] = []
    warm_ms: List[float] = []
    async with httpx.AsyncClient(timeout=30.0) as client:
        for i in range(seek_trials):
            fwd_off = min(file_size - CHUNK_BYTES, max(0, sustained_offset + (12 + i * 2) * 1024 * 1024))
            back_off = max(0, sustained_offset - (4 + i * 2) * 1024 * 1024)
            for rng, bucket in (
                (f"bytes={fwd_off}-{fwd_off + CHUNK_BYTES - 1}", seek_fwd_ms),
                (f"bytes={back_off}-{back_off + CHUNK_BYTES - 1}", seek_back_ms),
                ("bytes=0-524287", warm_ms),
            ):
                t0 = time.perf_counter()
                async with client.stream("GET", url, headers={**HEADERS, "Range": rng}) as resp:
                    if resp.status_code in (200, 206):
                        async for ch in resp.aiter_bytes():
                            if ch:
                                bucket.append((time.perf_counter() - t0) * 1000.0)
                                break
        # Rapid 3-step seek
        for step_mb in (24, 60, 100):
            r_off = min(file_size - CHUNK_BYTES, step_mb * 1024 * 1024)
            t0 = time.perf_counter()
            async with client.stream("GET", url, headers={**HEADERS, "Range": f"bytes={r_off}-{r_off + CHUNK_BYTES - 1}"}) as resp:
                if resp.status_code in (200, 206):
                    async for ch in resp.aiter_bytes():
                        if ch:
                            seek_rapid_ms.append((time.perf_counter() - t0) * 1000.0)
                            break

    h_after = bsv._fetch_rust_health(RUST_HEALTH_URL)
    return {
        "workload": workload,
        "file_size_mb": round(file_size / (1024 * 1024), 1),
        "libvlc_cold": libvlc_cold,
        "sustained_4mb": {
            "offset_mb": round(sustained_offset / (1024 * 1024), 1),
            "bytes": total_got,
            "first_byte_ms": round(first_byte_ms or 0.0, 2),
            "total_ms": round(sustained_s * 1000.0, 2),
            "throughput_mbs": round(sustained_mbs, 3),
        },
        "warm_head_ttfb_ms": {"median": round(statistics.median(warm_ms), 2) if warm_ms else 0.0, "p95": _percentile(warm_ms, 0.95), "samples": [round(x, 2) for x in warm_ms]},
        "seek_fwd_ttfb_ms": {"median": round(statistics.median(seek_fwd_ms), 2) if seek_fwd_ms else 0.0, "p95": _percentile(seek_fwd_ms, 0.95), "samples": [round(x, 2) for x in seek_fwd_ms]},
        "seek_back_ttfb_ms": {"median": round(statistics.median(seek_back_ms), 2) if seek_back_ms else 0.0, "p95": _percentile(seek_back_ms, 0.95), "samples": [round(x, 2) for x in seek_back_ms]},
        "seek_rapid_ttfb_ms": {"median": round(statistics.median(seek_rapid_ms), 2) if seek_rapid_ms else 0.0, "p95": _percentile(seek_rapid_ms, 0.95), "samples": [round(x, 2) for x in seek_rapid_ms]},
        "rust_health_delta_vlc": bsv._diff_rust_health(h_before, h_after_vlc),
        "rust_health_delta_total": bsv._diff_rust_health(h_before, h_after),
    }


def main() -> int:
    cmc_files = _discover_workloads("cmc", count=len(CONFIGS))
    ctrl_files = _discover_workloads("control", count=len(CONFIGS))
    if not cmc_files or not ctrl_files:
        print(f"ERROR: insufficient workloads cmc={len(cmc_files)} control={len(ctrl_files)}", file=sys.stderr)
        return 2

    out_dir = ROOT / "implementation" / "streaming-optimization"
    out_dir.mkdir(parents=True, exist_ok=True)
    run_id = time.strftime("%Y%m%dT%H%M%SZ", time.gmtime())
    results: Dict[str, Any] = {
        "run_id": run_id,
        "configs": {},
    }

    try:
        for idx, (label, adapt_stream, adapt_timeout) in enumerate(CONFIGS):
            print(f"=== Config {label}: TPOTG_ADAPTIVE_STREAMING={adapt_stream}, TPOTG_ADAPTIVE_TIMEOUT={adapt_timeout} ===", flush=True)
            verified = _apply_config(adapt_stream, adapt_timeout)
            cmc_path, cmc_sz = cmc_files[idx % len(cmc_files)]
            ctrl_path, ctrl_sz = ctrl_files[idx % len(ctrl_files)]
            base_off_mb = 40 + idx * 32

            try:
                cmc_res = asyncio.run(_measure_workload("cmc", cmc_path, cmc_sz, base_off_mb))
            except Exception as exc:
                cmc_res = {"workload": "cmc", "error": f"{type(exc).__name__}: {exc}"}
            try:
                ctrl_res = asyncio.run(_measure_workload("control", ctrl_path, ctrl_sz, base_off_mb))
            except Exception as exc:
                ctrl_res = {"workload": "control", "error": f"{type(exc).__name__}: {exc}"}
            results["configs"][label] = {
                "flags": {"TPOTG_ADAPTIVE_STREAMING": adapt_stream, "TPOTG_ADAPTIVE_TIMEOUT": adapt_timeout},
                "verified_process": verified,
                "cmc": cmc_res,
                "control": ctrl_res,
            }
            if "error" in cmc_res:
                print(f"  CMC: ERROR {cmc_res['error']}", flush=True)
            else:
                print(
                    f"  CMC: sustained={cmc_res['sustained_4mb']['throughput_mbs']} MB/s, "
                    f"ttfb={cmc_res['sustained_4mb']['first_byte_ms']} ms, "
                    f"vlc_adv={cmc_res['libvlc_cold'].get('events_ms', {}).get('first_timeline_advance_ms')}",
                    flush=True,
                )
            if "error" in ctrl_res:
                print(f"  CTRL: ERROR {ctrl_res['error']}", flush=True)
            else:
                print(
                    f"  CTRL: sustained={ctrl_res['sustained_4mb']['throughput_mbs']} MB/s, "
                    f"ttfb={ctrl_res['sustained_4mb']['first_byte_ms']} ms, "
                    f"vlc_adv={ctrl_res['libvlc_cold'].get('events_ms', {}).get('first_timeline_advance_ms')}",
                    flush=True,
                )
    finally:
        print("=== Cleaning up temporary A/B drop-ins and restoring default config (D: ON/ON) ===", flush=True)
        _cleanup_dropins()

    out_path = out_dir / "ab-live-results.json"
    out_path.write_text(json.dumps(results, indent=2), encoding="utf-8")
    print(f"Wrote {out_path}", flush=True)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
