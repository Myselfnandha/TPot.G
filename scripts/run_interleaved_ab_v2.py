#!/usr/bin/env python3
"""Randomized, interleaved live A/B/C/D benchmark for TPot.G streaming-v2.

Differences vs scripts/run_ab_live_benchmarks.py:
- Uses the EXACT SAME CMC (DC=4) and Control (DC=5) media files across all configs.
- Runs interleaved, randomized rounds to decouple DC4 RTT variance from config flags.
- Captures exact journalctl MKV probe-dance breakdown (per-request Range, bytes sent,
  cancelled requests, TTFB vs Rust wire ms vs implicit DC auth time).
- Supports optional --rounds (default 2), --configs (default A,B,C,D), --seed, and
  --output (default implementation/streaming-v2/raw-results.json).
- Always cleans up temporary /run/user/<uid>/systemd/user drop-ins in finally:.
"""

from __future__ import annotations

import argparse
import asyncio
import json
import math
import os
import random
import re
import sqlite3
import statistics
import subprocess
import sys
import time
from pathlib import Path
from typing import Any, Dict, List, Optional, Tuple
from urllib.parse import quote

import httpx

ROOT = Path(__file__).resolve().parents[1]
if str(ROOT / "scripts") not in sys.path:
    sys.path.insert(0, str(ROOT / "scripts"))

import bench_streaming_vlc as bsv

BASE_URL = "http://127.0.0.1:8088"
RUST_HEALTH_URL = "http://127.0.0.1:8099/health"
HEADERS = {"User-Agent": "VLC/3.0.21 LibVLC/3.0.21"}

ALL_CONFIGS: Dict[str, Tuple[str, str]] = {
    "A": ("0", "0"),
    "B": ("1", "0"),
    "C": ("0", "1"),
    "D": ("1", "1"),
}

SUSTAINED_BYTES = 4 * 1024 * 1024
CHUNK_BYTES = 512 * 1024


def _run_dir() -> Path:
    return Path(f"/run/user/{os.getuid()}/systemd/user")


def _dropin_paths() -> Tuple[Path, Path]:
    base = _run_dir()
    return (
        base / "tg-rust-core.service.d" / "99-ab-bench-v2.conf",
        base / "tg-power-suite.service.d" / "99-ab-bench-v2.conf",
    )


def _apply_config(adaptive_streaming: str, adaptive_timeout: str) -> Dict[str, Any]:
    rust_conf, py_conf = _dropin_paths()
    rust_conf.parent.mkdir(parents=True, exist_ok=True)
    py_conf.parent.mkdir(parents=True, exist_ok=True)
    rust_conf.write_text(
        f"[Service]\nEnvironment=TPOTG_ADAPTIVE_TIMEOUT={adaptive_timeout}\n",
        encoding="utf-8",
    )
    py_conf.write_text(
        f"[Service]\nEnvironment=TPOTG_ADAPTIVE_STREAMING={adaptive_streaming}\n"
        f"Environment=TPOTG_ADAPTIVE_TIMEOUT={adaptive_timeout}\n",
        encoding="utf-8",
    )
    subprocess.run(["systemctl", "--user", "daemon-reload"], check=True)
    subprocess.run(
        ["systemctl", "--user", "restart", "tg-rust-core.service", "tg-power-suite.service"],
        check=True,
    )

    # Wait up to 45s for tg-rust-core ready=true (which happens after tg-power-suite registers the session).
    health: Dict[str, Any] = {}
    deadline = time.monotonic() + 45.0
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

    py_ready = False
    deadline_py = time.monotonic() + 25.0
    while time.monotonic() < deadline_py:
        try:
            r = httpx.get(f"{BASE_URL}/api/health", timeout=2.0)
            if r.status_code < 500:
                py_ready = True
                break
        except Exception:
            pass
        time.sleep(0.4)
    if not py_ready:
        raise RuntimeError("Timed out waiting for tg-power-suite HTTP port 8088")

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
            f"Flag verification failed: expected py={adaptive_streaming}/rust={expected_rust}, "
            f"got py={py_flag}/rust={rust_flag}"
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
    subprocess.run(
        ["systemctl", "--user", "restart", "tg-rust-core.service", "tg-power-suite.service"],
        check=False,
    )


def _discover_single_workload(target: str) -> Tuple[str, int, str]:
    db = ROOT / "backend" / "data" / "history.db"
    conn = sqlite3.connect(f"file:{db}?mode=ro", uri=True)
    rows = conn.execute("SELECT chat_id, videos_json FROM cinema_videos_cache").fetchall()
    conn.close()
    for cid, vj in rows:
        try:
            vids = json.loads(vj)
        except Exception:
            continue
        for v in vids:
            fn = str(v.get("filename") or "")
            sz = int(v.get("file_size") or v.get("size") or 0)
            mid = v.get("message_id") or v.get("id")
            if not mid:
                continue
            fl = fn.lower()
            ok = (
                (target == "cmc" and "ep38" in fl and "celebrity master chef" in fl)
                or (target == "control" and "s01e56" in fl and "the court" in fl)
            )
            if ok:
                return f"/dl/{quote(str(cid))}/{int(mid)}/{quote(fn)}", sz, fn
    raise RuntimeError(f"Could not find pinned workload for target={target}")


_RE_INCOMING = re.compile(r"Incoming stream request from [^:]+: Range=([^\s]+)")
_RE_CANCELLED = re.compile(r"Stream cancelled at byte ([\d,]+) \(delivered ([\d,]+)/([\d,]+)B in ([\d.]+)s\)")
_RE_COMPLETE = re.compile(r"Complete: sent ([\d,]+)/([\d,]+)B in ([\d.]+)s")
_RE_TTFB = re.compile(
    r"Seek target chunk 1/\d+ \(([\d,]+)B\) delivered in ([\d.]+)s \(TTFB\) "
    r"\[queue=([\d.]+)ms, rate=([\d.]+)ms, lease=([\d.]+)ms, "
    r"(?:auth=([\d.]+)ms, )?"
    r"wire=([\d.]+)ms \(Rust=([\d.]+)ms/Py=([\d.]+)ms\), fb=([\d.]+)ms, src=(\w+), gen=(\d+)\]"
)


def _parse_journal_window(since_epoch: float, until_epoch: float) -> Dict[str, Any]:
    since_str = time.strftime("%Y-%m-%d %H:%M:%S", time.localtime(since_epoch))
    until_str = time.strftime("%Y-%m-%d %H:%M:%S", time.localtime(until_epoch + 1.0))
    cmd = [
        "journalctl", "--user",
        "-u", "tg-power-suite.service",
        "--since", since_str,
        "--until", until_str,
        "--no-pager", "-o", "short-unix",
    ]
    out = subprocess.check_output(cmd, text=True, errors="ignore")
    ranges: List[str] = []
    cancelled_events: List[Dict[str, Any]] = []
    completed_events: List[Dict[str, Any]] = []
    ttfb_events: List[Dict[str, Any]] = []
    ram_hits = 0
    for line in out.splitlines():
        if "RAM Header Cache HIT" in line or "RAM Multi-Segment HIT" in line:
            ram_hits += 1
        m = _RE_INCOMING.search(line)
        if m:
            ranges.append(m.group(1))
            continue
        m = _RE_CANCELLED.search(line)
        if m:
            delivered = int(m.group(2).replace(",", ""))
            req_len = int(m.group(3).replace(",", ""))
            dur_s = float(m.group(4))
            cancelled_events.append({
                "delivered_bytes": delivered,
                "requested_bytes": req_len,
                "duration_s": dur_s,
            })
            continue
        m = _RE_COMPLETE.search(line)
        if m:
            completed_events.append({
                "delivered_bytes": int(m.group(1).replace(",", "")),
                "requested_bytes": int(m.group(2).replace(",", "")),
                "duration_s": float(m.group(3)),
            })
            continue
        m = _RE_TTFB.search(line)
        if m:
            ttfb_ms = float(m.group(2)) * 1000.0
            auth_ms = float(m.group(6)) if m.group(6) is not None else 0.0
            rust_wire_ms = float(m.group(8))
            ttfb_events.append({
                "bytes": int(m.group(1).replace(",", "")),
                "ttfb_ms": round(ttfb_ms, 2),
                "queue_ms": float(m.group(3)),
                "rate_ms": float(m.group(4)),
                "dc_auth_ms": round(auth_ms, 2),
                "rust_wire_ms": rust_wire_ms,
                "non_wire_overhead_ms": round(max(0.0, ttfb_ms - rust_wire_ms), 2),
                "src": m.group(11),
                "gen": int(m.group(12)),
            })
    wasted_bytes_cancelled = sum(e["delivered_bytes"] for e in cancelled_events)
    return {
        "incoming_ranges": ranges,
        "incoming_count": len(ranges),
        "ram_hits": ram_hits,
        "cancelled_count": len(cancelled_events),
        "completed_count": len(completed_events),
        "wasted_bytes_cancelled": wasted_bytes_cancelled,
        "cancelled_events": cancelled_events,
        "ttfb_events": ttfb_events,
    }


def _pct(vals: List[float], p: float) -> float:
    if not vals:
        return 0.0
    s = sorted(vals)
    idx = max(0, min(len(s) - 1, math.ceil(len(s) * p) - 1))
    return round(s[idx], 2)


async def _measure_sustained(url: str, file_size: int, offset_mb: int) -> Dict[str, Any]:
    off = min(file_size - SUSTAINED_BYTES - 1024 * 1024, offset_mb * 1024 * 1024)
    off = max(CHUNK_BYTES * 4, (off // CHUNK_BYTES) * CHUNK_BYTES)
    t0 = time.perf_counter()
    first_byte_ms: Optional[float] = None
    total_bytes = 0
    async with httpx.AsyncClient(timeout=60.0) as client:
        async with client.stream(
            "GET",
            url,
            headers={**HEADERS, "Range": f"bytes={off}-{off + SUSTAINED_BYTES - 1}"},
        ) as resp:
            if resp.status_code not in (200, 206):
                raise RuntimeError(f"sustained HTTP {resp.status_code}")
            async for ch in resp.aiter_bytes():
                if ch:
                    if first_byte_ms is None:
                        first_byte_ms = (time.perf_counter() - t0) * 1000.0
                    total_bytes += len(ch)
    dur_s = max(0.001, time.perf_counter() - t0)
    return {
        "offset_mb": round(off / (1024 * 1024), 1),
        "bytes": total_bytes,
        "first_byte_ms": round(first_byte_ms or 0.0, 2),
        "total_ms": round(dur_s * 1000.0, 2),
        "throughput_mbs": round((total_bytes / (1024 * 1024)) / dur_s, 3),
    }


def _summarize(trials: List[Dict[str, Any]]) -> Dict[str, Any]:
    ok_vlc = [t for t in trials if "error" not in t and t.get("libvlc_cold", {}).get("events_ms", {}).get("first_timeline_advance_ms") is not None]
    ok_sus = [t for t in trials if "error" not in t and t.get("sustained_4mb", {}).get("bytes", 0) == SUSTAINED_BYTES]
    adv_vals = [float(t["libvlc_cold"]["events_ms"]["first_timeline_advance_ms"]) for t in ok_vlc]
    sus_mbs = [float(t["sustained_4mb"]["throughput_mbs"]) for t in ok_sus]
    sus_ttfb = [float(t["sustained_4mb"]["first_byte_ms"]) for t in ok_sus]
    cancel_rates = []
    wasted_bytes = []
    ewma_rtts = []
    for t in trials:
        d = t.get("rust_health_delta_vlc") or {}
        req = int(d.get("chunks_requested", 0) or 0)
        can = int(d.get("chunks_cancelled", 0) or 0)
        if req > 0:
            cancel_rates.append(round(100.0 * can / req, 1))
        jd = t.get("journal_vlc") or {}
        wasted_bytes.append(int(jd.get("wasted_bytes_cancelled", 0) or 0))
        dc_after = (t.get("rust_health_after_vlc") or {}).get("dc_metrics") or {}
        target_dc = "4" if t.get("workload") == "cmc" else "5"
        if target_dc in dc_after:
            ewma_rtts.append(float(dc_after[target_dc].get("ewma_rtt_ms", 0.0)))
    failures = sum(1 for t in trials if "error" in t or t.get("libvlc_cold", {}).get("events_ms", {}).get("first_timeline_advance_ms") is None)
    return {
        "n_trials": len(trials),
        "n_vlc_ok": len(ok_vlc),
        "n_sustained_ok": len(ok_sus),
        "failures": failures,
        "vlc_advance_ms": {
            "median": round(statistics.median(adv_vals), 2) if adv_vals else 0.0,
            "p95": _pct(adv_vals, 0.95),
            "max": round(max(adv_vals), 2) if adv_vals else 0.0,
            "samples": [round(x, 2) for x in adv_vals],
        },
        "sustained_mbs": {
            "median": round(statistics.median(sus_mbs), 3) if sus_mbs else 0.0,
            "p95": _pct(sus_mbs, 0.95),
            "max": round(max(sus_mbs), 3) if sus_mbs else 0.0,
            "samples": sus_mbs,
        },
        "sustained_ttfb_ms": {
            "median": round(statistics.median(sus_ttfb), 2) if sus_ttfb else 0.0,
            "p95": _pct(sus_ttfb, 0.95),
            "max": round(max(sus_ttfb), 2) if sus_ttfb else 0.0,
        },
        "vlc_cancel_rate_pct": {
            "median": round(statistics.median(cancel_rates), 1) if cancel_rates else 0.0,
            "samples": cancel_rates,
        },
        "vlc_wasted_bytes_cancelled": {
            "median": round(statistics.median(wasted_bytes), 0) if wasted_bytes else 0,
            "samples": wasted_bytes,
        },
        "dc_ewma_rtt_ms": {
            "median": round(statistics.median(ewma_rtts), 1) if ewma_rtts else 0.0,
            "samples": [round(x, 1) for x in ewma_rtts],
        },
    }


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--rounds", type=int, default=2)
    parser.add_argument("--configs", type=str, default="A,B,C,D")
    parser.add_argument("--seed", type=int, default=42)
    parser.add_argument("--output", type=str, default="implementation/streaming-v2/raw-results.json")
    parser.add_argument("--vlc-timeout", type=float, default=28.0)
    args = parser.parse_args()

    config_labels = [c.strip().upper() for c in args.configs.split(",") if c.strip()]
    for c in config_labels:
        if c not in ALL_CONFIGS:
            print(f"Unknown config: {c}", file=sys.stderr)
            return 2

    cmc_path, cmc_sz, cmc_fn = _discover_single_workload("cmc")
    ctrl_path, ctrl_sz, ctrl_fn = _discover_single_workload("control")

    rng = random.Random(args.seed)
    schedule: List[Tuple[int, str]] = []
    for r_idx in range(args.rounds):
        order = list(config_labels)
        rng.shuffle(order)
        for lbl in order:
            schedule.append((r_idx + 1, lbl))

    run_id = time.strftime("%Y%m%dT%H%M%SZ", time.gmtime())
    out_path = ROOT / args.output
    out_path.parent.mkdir(parents=True, exist_ok=True)

    results: Dict[str, Any] = {
        "schema_version": 2,
        "run_id": run_id,
        "seed": args.seed,
        "rounds": args.rounds,
        "schedule": [{"round": r, "config": c} for r, c in schedule],
        "workloads": {
            "cmc": {"label": "Celebrity Master Chef S01 EP38 (DC=4)", "file_size_bytes": cmc_sz},
            "control": {"label": "The Court S01E56 (DC=5)", "file_size_bytes": ctrl_sz},
        },
        "trials": [],
        "summary": {},
    }

    print(f"Schedule ({len(schedule)} runs): {schedule}", flush=True)
    try:
        for step_idx, (rnd, lbl) in enumerate(schedule):
            adapt_stream, adapt_timeout = ALL_CONFIGS[lbl]
            print(
                f"\n[{step_idx + 1}/{len(schedule)}] Round {rnd} Config {lbl} "
                f"(TPOTG_ADAPTIVE_STREAMING={adapt_stream}, TPOTG_ADAPTIVE_TIMEOUT={adapt_timeout})",
                flush=True,
            )
            verified = _apply_config(adapt_stream, adapt_timeout)
            offset_mb = 48 + step_idx * 16

            # Interleave workload order by parity of step_idx
            wl_order = [("cmc", cmc_path, cmc_sz), ("control", ctrl_path, ctrl_sz)]
            if step_idx % 2 == 1:
                wl_order.reverse()

            for wl_name, wl_path, wl_sz in wl_order:
                url = BASE_URL + wl_path
                h_before = bsv._fetch_rust_health(RUST_HEALTH_URL)
                t_wall_start = time.time()
                trial: Dict[str, Any] = {
                    "step": step_idx + 1,
                    "round": rnd,
                    "config": lbl,
                    "flags": {
                        "TPOTG_ADAPTIVE_STREAMING": adapt_stream,
                        "TPOTG_ADAPTIVE_TIMEOUT": adapt_timeout,
                    },
                    "workload": wl_name,
                    "dc": 4 if wl_name == "cmc" else 5,
                    "verified_process": verified,
                }
                try:
                    libvlc_cold = bsv._probe_libvlc_events(url, timeout_s=args.vlc_timeout)
                    t_vlc_end = time.time()
                    h_after_vlc = bsv._fetch_rust_health(RUST_HEALTH_URL)
                    journal_vlc = _parse_journal_window(t_wall_start, t_vlc_end)
                    sustained = asyncio.run(_measure_sustained(url, wl_sz, offset_mb))
                    h_after_all = bsv._fetch_rust_health(RUST_HEALTH_URL)
                    trial.update({
                        "libvlc_cold": libvlc_cold,
                        "journal_vlc": journal_vlc,
                        "sustained_4mb": sustained,
                        "rust_health_delta_vlc": bsv._diff_rust_health(h_before, h_after_vlc),
                        "rust_health_delta_total": bsv._diff_rust_health(h_before, h_after_all),
                        "rust_health_after_vlc": {
                            "dc_metrics": h_after_vlc.get("dc_metrics", {}),
                            "chunks_requested": h_after_vlc.get("chunks_requested", 0),
                            "chunks_completed": h_after_vlc.get("chunks_completed", 0),
                            "chunks_cancelled": h_after_vlc.get("chunks_cancelled", 0),
                            "chunks_timed_out": h_after_vlc.get("chunks_timed_out", 0),
                            "chunks_failed": h_after_vlc.get("chunks_failed", 0),
                            "cache_entries": h_after_vlc.get("cache_entries", 0),
                            "cache_bytes": h_after_vlc.get("cache_bytes", 0),
                        },
                    })
                    adv = libvlc_cold.get("events_ms", {}).get("first_timeline_advance_ms")
                    dc_key = str(trial["dc"])
                    ewma = (h_after_vlc.get("dc_metrics") or {}).get(dc_key, {}).get("ewma_rtt_ms")
                    print(
                        f"  {wl_name:7s} (DC={dc_key}): vlc_adv={adv}ms, "
                        f"sustained={sustained['throughput_mbs']} MB/s, "
                        f"ewma_rtt={ewma}ms, "
                        f"reqs={journal_vlc['incoming_count']}, "
                        f"wasted={journal_vlc['wasted_bytes_cancelled']}B",
                        flush=True,
                    )
                except Exception as exc:
                    trial["error"] = f"{type(exc).__name__}: {exc}"
                    print(f"  {wl_name:7s}: ERROR {trial['error']}", flush=True)

                results["trials"].append(trial)
                # Checkpoint after every workload so partial data is never lost
                out_path.write_text(json.dumps(results, indent=2), encoding="utf-8")

        for lbl in config_labels:
            results["summary"][lbl] = {}
            for wl_name in ("cmc", "control"):
                subset = [t for t in results["trials"] if t["config"] == lbl and t["workload"] == wl_name]
                results["summary"][lbl][wl_name] = _summarize(subset)

        out_path.write_text(json.dumps(results, indent=2), encoding="utf-8")
        print(f"\nWrote {out_path}", flush=True)
    finally:
        print("=== Cleaning up temporary drop-ins and restoring default services ===", flush=True)
        _cleanup_dropins()

    return 0


if __name__ == "__main__":
    raise SystemExit(main())
