#!/usr/bin/env python3
"""Controlled randomized A/B lead-time benchmark for Streaming V3 predictive prewarm.

Compares:
  - none   (baseline, no prewarm request)
  - low    (local metadata only, 0 Telegram RPCs)
  - medium (DC pre-auth only, 0 media bytes)
  - high   (DC pre-auth + bounded head/tail prewarm)

Across lead times: 0.0, 0.5, 1.0, 2.0, 3.0, 5.0 seconds.
Workloads:
  - cmc     (Celebrity MasterChef, foreign DC=4)
  - control (normal home-DC=5 control file)

Never prints credentials, auth tokens, chat_ids, message_ids, or stream URLs.
"""

from __future__ import annotations

import argparse
import asyncio
import json
import os
import random
import statistics
import sys
import time
from pathlib import Path
from typing import Any, Dict, List, Tuple

import httpx

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT / "scripts"))
from bench_streaming_vlc import _auto_discover_stream_path, _fetch_rust_health  # noqa: E402


LEAD_TIMES = [0.0, 0.5, 1.0, 2.0, 3.0, 5.0]
OUT_PATH = ROOT / "implementation" / "streaming-v3" / "raw-results.json"


def _parse_chat_msg_from_path(stream_path: str) -> Tuple[str, str]:
    # Format: /dl/<chat_id>/<msg_id>/<filename>
    parts = [p for p in stream_path.strip("/").split("/") if p]
    if len(parts) < 3:
        raise RuntimeError("Unexpected stream path format")
    return parts[1], parts[2]


def _nearest_rank_p95(values: List[float]) -> float:
    if not values:
        return 0.0
    s = sorted(values)
    idx = max(0, min(len(s) - 1, int((0.95 * len(s)) + 0.999999) - 1))
    return round(s[idx], 2)


def _health_delta(before: Dict[str, Any], after: Dict[str, Any]) -> Dict[str, Any]:
    keys = [
        "chunks_requested",
        "chunks_completed",
        "chunks_cancelled",
        "chunks_timed_out",
        "chunks_failed",
        "bytes_delivered",
        "cache_hits",
        "cache_misses",
    ]
    delta: Dict[str, Any] = {}
    for k in keys:
        delta[k] = int(after.get(k, 0)) - int(before.get(k, 0))
    dc_delta: Dict[str, Any] = {}
    b_dc = before.get("dc_metrics") or {}
    a_dc = after.get("dc_metrics") or {}
    for dc_id, av in a_dc.items():
        bv = b_dc.get(dc_id) or {}
        d_req = int(av.get("requests", 0)) - int(bv.get("requests", 0))
        if d_req > 0:
            dc_delta[str(dc_id)] = {
                "requests": d_req,
                "completed": int(av.get("completed", 0)) - int(bv.get("completed", 0)),
                "errors": int(av.get("errors", 0)) - int(bv.get("errors", 0)),
                "timeouts": int(av.get("timeouts", 0)) - int(bv.get("timeouts", 0)),
                "flood_waits": int(av.get("flood_waits", 0)) - int(bv.get("flood_waits", 0)),
                "bytes_delivered": int(av.get("bytes_delivered", 0)) - int(bv.get("bytes_delivered", 0)),
                "ewma_rtt_ms": av.get("ewma_rtt_ms", 0.0),
            }
    delta["dc_metrics"] = dc_delta
    return delta


def _load_existing() -> Dict[str, Any]:
    if OUT_PATH.exists():
        try:
            data = json.loads(OUT_PATH.read_text(encoding="utf-8"))
            if isinstance(data, dict):
                return data
        except Exception:
            pass
    return {}


def _summarize_trials(trials: List[Dict[str, Any]]) -> Dict[str, Any]:
    groups: Dict[str, List[Dict[str, Any]]] = {}
    for t in trials:
        if not t.get("ok"):
            continue
        gkey = f"{t['workload']}|{t['tier']}|lead={t['lead_time_s']}"
        groups.setdefault(gkey, []).append(t)
    summary: Dict[str, Any] = {}
    for gkey, items in sorted(groups.items()):
        ttfbs = [x["ttfb_ms"] for x in items if x.get("ttfb_ms") is not None]
        seeks = [x["seek_ttfb_ms"] for x in items if x.get("seek_ttfb_ms") is not None]
        prewarms = [x["prewarm_http_ms"] for x in items if x.get("prewarm_http_ms") is not None]
        totals = [x["total_elapsed_ms"] for x in items if x.get("total_elapsed_ms") is not None]
        summary[gkey] = {
            "n": len(items),
            "ttfb_median_ms": round(statistics.median(ttfbs), 2) if ttfbs else 0.0,
            "ttfb_p95_ms": _nearest_rank_p95(ttfbs),
            "seek_median_ms": round(statistics.median(seeks), 2) if seeks else 0.0,
            "seek_p95_ms": _nearest_rank_p95(seeks),
            "prewarm_http_median_ms": round(statistics.median(prewarms), 2) if prewarms else 0.0,
            "total_elapsed_median_ms": round(statistics.median(totals), 2) if totals else 0.0,
        }
    return summary


async def _run_single_trial(
    client: httpx.AsyncClient,
    base_url: str,
    rust_health_url: str,
    workload: str,
    stream_path: str,
    chat_id: str,
    msg_id: str,
    tier: str,
    lead_time_s: float,
    headers: Dict[str, str],
) -> Dict[str, Any]:
    stream_url = base_url.rstrip("/") + "/" + stream_path.lstrip("/")
    prewarm_url = f"{base_url.rstrip('/')}/api/media/prewarm/{chat_id}/{msg_id}?confidence={tier}"
    before = _fetch_rust_health(rust_health_url)
    t_trial_start = time.monotonic()

    record: Dict[str, Any] = {
        "ts_utc": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime()),
        "workload": workload,
        "tier": tier,
        "lead_time_s": lead_time_s,
        "ok": False,
        "prewarm_status": None,
        "prewarm_http_ms": None,
        "ttfb_ms": None,
        "first_1mb_ms": None,
        "delivered_mbs": None,
        "seek_ttfb_ms": None,
        "total_elapsed_ms": None,
        "error": None,
        "rust_delta": {},
    }

    try:
        if tier != "none":
            tp0 = time.monotonic()
            resp = await client.post(prewarm_url, headers=headers, timeout=15.0)
            record["prewarm_http_ms"] = round((time.monotonic() - tp0) * 1000.0, 2)
            record["prewarm_status"] = resp.status_code
            if resp.status_code >= 400:
                record["error"] = f"prewarm HTTP {resp.status_code}"
                return record
            if lead_time_s > 0:
                await asyncio.sleep(lead_time_s)

        # Cold head Range probe (first 512 KiB — enough to measure TTFB + initial transfer).
        req_headers = {**headers, "User-Agent": "VLC/3.0.21 LibVLC/3.0.21", "Range": "bytes=0-524287"}
        t0 = time.monotonic()
        first_byte_at = None
        total_bytes = 0
        async with client.stream("GET", stream_url, headers=req_headers, timeout=45.0) as r:
            if r.status_code not in (200, 206):
                record["error"] = f"stream HTTP {r.status_code}"
                return record
            async for chunk in r.aiter_bytes(65536):
                if not chunk:
                    continue
                if first_byte_at is None:
                    first_byte_at = time.monotonic()
                total_bytes += len(chunk)
        t1 = time.monotonic()
        if first_byte_at is not None:
            record["ttfb_ms"] = round((first_byte_at - t0) * 1000.0, 2)
        dur_s = max(t1 - t0, 1e-6)
        record["first_1mb_ms"] = round(dur_s * 1000.0, 2)
        record["delivered_mbs"] = round((total_bytes / (1024.0 * 1024.0)) / dur_s, 3)

        # Forward seek probe (+50 MiB).
        seek_headers = {**headers, "User-Agent": "VLC/3.0.21 LibVLC/3.0.21", "Range": "bytes=52428800-52953087"}
        ts0 = time.monotonic()
        seek_fb = None
        async with client.stream("GET", stream_url, headers=seek_headers, timeout=45.0) as rs:
            if rs.status_code in (200, 206):
                async for chunk in rs.aiter_bytes(65536):
                    if chunk and seek_fb is None:
                        seek_fb = time.monotonic()
                        break
        if seek_fb is not None:
            record["seek_ttfb_ms"] = round((seek_fb - ts0) * 1000.0, 2)

        record["total_elapsed_ms"] = round((time.monotonic() - t_trial_start) * 1000.0, 2)
        record["ok"] = True
    except Exception as exc:
        record["error"] = f"{type(exc).__name__}: {str(exc)[:120]}"
    finally:
        after = _fetch_rust_health(rust_health_url)
        record["rust_delta"] = _health_delta(before, after)

    return record


async def main_async(args: argparse.Namespace) -> int:
    headers: Dict[str, str] = {}
    token = os.getenv("TPOTG_BENCH_AUTH_TOKEN", "").strip()
    if token:
        headers["Authorization"] = f"Bearer {token}"

    workloads: List[Tuple[str, str]] = []
    for w in args.workloads.split(","):
        w = w.strip()
        if not w:
            continue
        sp = _auto_discover_stream_path(w)
        workloads.append((w, sp))

    tiers = [t.strip() for t in args.tiers.split(",") if t.strip()]
    lead_times = [float(x.strip()) for x in args.lead_times.split(",") if x.strip()]

    plan: List[Tuple[str, str, str, float]] = []
    for _rep in range(args.repeats):
        for w, sp in workloads:
            for tier in tiers:
                if tier == "none":
                    plan.append((w, sp, tier, 0.0))
                else:
                    for lt in lead_times:
                        plan.append((w, sp, tier, lt))

    rng = random.Random(args.seed)
    rng.shuffle(plan)

    existing = _load_existing()
    run_id = f"prewarm-ab-{time.strftime('%Y%m%dT%H%M%SZ', time.gmtime())}"
    trials: List[Dict[str, Any]] = []
    OUT_PATH.parent.mkdir(parents=True, exist_ok=True)

    print(f"[prewarm-ab] run_id={run_id} total_trials={len(plan)} workloads={[w for w, _ in workloads]}")

    async with httpx.AsyncClient() as client:
        for idx, (w, sp, tier, lt) in enumerate(plan, start=1):
            chat_id, msg_id = _parse_chat_msg_from_path(sp)
            rec = await _run_single_trial(
                client=client,
                base_url=args.base_url,
                rust_health_url=args.rust_health_url,
                workload=w,
                stream_path=sp,
                chat_id=chat_id,
                msg_id=msg_id,
                tier=tier,
                lead_time_s=lt,
                headers=headers,
            )
            trials.append(rec)
            print(
                f"[{idx}/{len(plan)}] {w} tier={tier} lead={lt:.1f}s "
                f"ok={rec['ok']} prewarm={rec['prewarm_http_ms']}ms "
                f"ttfb={rec['ttfb_ms']}ms seek={rec['seek_ttfb_ms']}ms "
                f"err={rec['error'] or 'none'}",
                flush=True,
            )
            # Save incrementally under unique run_id AND latest summary so history is never overwritten.
            run_record = {
                "run_id": run_id,
                "seed": args.seed,
                "completed_trials": len(trials),
                "total_trials": len(plan),
                "summary": _summarize_trials(trials),
                "trials": trials,
            }
            runs = existing.setdefault("runs", {})
            runs[run_id] = run_record
            existing["v3_prewarm_ab"] = run_record
            OUT_PATH.write_text(json.dumps(existing, indent=2), encoding="utf-8")
            if idx < len(plan) and args.cooldown_s > 0:
                await asyncio.sleep(args.cooldown_s)

    print(f"[prewarm-ab] COMPLETE. Saved {len(trials)} trials to {OUT_PATH}")
    return 0


def main() -> int:
    parser = argparse.ArgumentParser(description="Streaming V3 prewarm lead-time A/B benchmark")
    parser.add_argument("--base-url", default="http://127.0.0.1:8088")
    parser.add_argument("--rust-health-url", default="http://127.0.0.1:8099/health")
    parser.add_argument("--workloads", default="cmc,control")
    parser.add_argument("--tiers", default="none,low,medium,high")
    parser.add_argument("--lead-times", default="0,0.5,1,2,3,5")
    parser.add_argument("--repeats", type=int, default=1)
    parser.add_argument("--cooldown-s", type=float, default=1.5)
    parser.add_argument("--seed", type=int, default=20261226)
    args = parser.parse_args()
    return asyncio.run(main_async(args))


if __name__ == "__main__":
    raise SystemExit(main())
