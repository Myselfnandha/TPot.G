#!/usr/bin/env python3
"""Reusable local benchmark harness for TPot.G streaming & external VLC playback.

Supports:
- `--mode simulated` (default): deterministic isolated StreamEngine benchmark (no live Telegram or VLC required).
- `--mode live`: benchmarks against an authorized local TPot.G backend (`--base-url`) with `--stream-path`
  and optional external VLC (`--vlc-bin`). Never prints credentials, session strings, or stream tokens.

Outputs JSON, CSV, and Markdown summaries to `--out-dir` (default: `implementation/benchmarks`).
"""

from __future__ import annotations

import argparse
import asyncio
import csv
import json
import os
import statistics
import sys
import time
import tracemalloc
from pathlib import Path
from typing import Any, Dict, List
from unittest.mock import AsyncMock, MagicMock, patch

ROOT = Path(__file__).resolve().parents[1]
if str(ROOT / "backend") not in sys.path:
    sys.path.insert(0, str(ROOT / "backend"))


def _summarize(samples_ms: List[float], include_raw: bool = True) -> Dict[str, Any]:
    if not samples_ms:
        out: Dict[str, Any] = {"n": 0, "min_ms": 0.0, "median_ms": 0.0, "p95_ms": 0.0, "max_ms": 0.0, "percentile_method": "nearest-rank"}
        if include_raw:
            out["samples_ms"] = []
        return out
    ordered = sorted(samples_ms)
    # Nearest-rank percentile: ceil(0.95 * n) - 1 clamped to [0, n-1]
    import math
    p95_idx = max(0, min(len(ordered) - 1, math.ceil(len(ordered) * 0.95) - 1))
    out = {
        "n": len(ordered),
        "min_ms": round(ordered[0], 2),
        "median_ms": round(statistics.median(ordered), 2),
        "p95_ms": round(ordered[p95_idx], 2),
        "max_ms": round(ordered[-1], 2),
        "percentile_method": "nearest-rank",
    }
    if include_raw:
        out["samples_ms"] = [round(x, 2) for x in samples_ms]
    return out


def _fetch_rust_health(rust_health_url: str) -> Dict[str, Any]:
    import httpx
    try:
        r = httpx.get(rust_health_url, timeout=2.0)
        if r.status_code == 200:
            return r.json()
    except Exception:
        pass
    return {}


def _diff_rust_health(before: Dict[str, Any], after: Dict[str, Any]) -> Dict[str, Any]:
    keys = (
        "chunks_requested",
        "chunks_completed",
        "chunks_cancelled",
        "chunks_timed_out",
        "chunks_failed",
        "bytes_delivered",
        "cache_hits",
        "cache_misses",
    )
    delta: Dict[str, Any] = {}
    for k in keys:
        if k in before or k in after:
            delta[k] = max(0, int(after.get(k, 0)) - int(before.get(k, 0)))
    dc_before = before.get("dc_metrics") or {}
    dc_after = after.get("dc_metrics") or {}
    if dc_after:
        delta["dc_metrics_after"] = dc_after
        dc_delta: Dict[str, Any] = {}
        for dc, m_after in dc_after.items():
            m_before = dc_before.get(dc) or {}
            dc_delta[dc] = {
                fld: max(0, int(m_after.get(fld, 0)) - int(m_before.get(fld, 0)))
                for fld in ("requests", "completed", "errors", "timeouts", "flood_waits", "cache_hits", "cache_misses", "bytes_delivered", "slow_requests")
            }
            dc_delta[dc]["ewma_rtt_ms"] = m_after.get("ewma_rtt_ms", 0.0)
        delta["dc_metrics_delta"] = dc_delta
    return delta


async def _run_simulated(iterations: int) -> Dict[str, Any]:
    from telethon.tl.types import Document
    from app.services.stream_buffer import stream_buffer
    from app.services.stream_cache import stream_cache_service
    from app.services.stream_engine import RustOnlyPlaybackError, StreamEngine
    from app.telegram_client import TelegramClientManager

    tracemalloc.start()
    engine = StreamEngine()
    chunk_sz = 512 * 1024
    file_sz = 4 * 1024 * 1024
    payload = b"B" * chunk_sz
    fake_doc = Document(
        id=777, access_hash=123, file_reference=b"ref", date=None,
        mime_type="video/mp4", size=file_sz, dc_id=5, thumbs=None,
        video_thumbs=None, attributes=[],
    )
    fake_msg = MagicMock(media=fake_doc, file=MagicMock(size=file_sz, name="bench.mp4", mime_type="video/mp4"), date=None)
    client = MagicMock()
    client.session = MagicMock(dc_id=5, user_id="111")
    client.is_connected = MagicMock(return_value=True)

    results: Dict[str, Dict[str, Any]] = {}

    # 1. Warm RAM cache hit TTFB
    stream_buffer.clear()
    stream_cache_service.clear_cache()
    stream_buffer.push("bench_cid", 777, 0, payload)
    warm_ms: List[float] = []
    with patch.object(TelegramClientManager, "get_active_streaming_clients", AsyncMock(return_value=[client])), \
         patch.object(TelegramClientManager, "get_relay_channel_id", return_value=None):
        for _ in range(iterations):
            t0 = time.perf_counter()
            async for _chunk in engine.stream_media(
                client=client, chat_id="bench_cid", message_id=777, start=0,
                length=chunk_sz, file_size=file_sz, is_media_player=True,
                clean_name="bench.mp4", message=fake_msg,
            ):
                warm_ms.append((time.perf_counter() - t0) * 1000.0)
                break
    results["warm_ram_ttfb"] = _summarize(warm_ms)

    # 2. Cold simulated Rust TTFB (50 ms wire delay)
    cold_ms: List[float] = []
    async def sim_rust_chunk(**_kwargs):
        await asyncio.sleep(0.05)
        return payload
    with patch("app.services.rust_bridge.rust_bridge.is_healthy", AsyncMock(return_value=True)), \
         patch("app.services.rust_bridge.rust_bridge.is_dc_authed", return_value=True), \
         patch("app.services.rust_bridge.rust_bridge.stream_chunk", side_effect=sim_rust_chunk), \
         patch.object(TelegramClientManager, "get_active_streaming_clients", AsyncMock(return_value=[client])), \
         patch.object(TelegramClientManager, "get_relay_channel_id", return_value=None):
        for i in range(iterations):
            stream_buffer.clear()
            stream_cache_service.clear_cache()
            t0 = time.perf_counter()
            async for _chunk in engine.stream_media(
                client=client, chat_id="bench_cold", message_id=777 + i, start=0,
                length=chunk_sz, file_size=file_sz, is_media_player=True,
                clean_name="cold.mp4", message=fake_msg,
            ):
                cold_ms.append((time.perf_counter() - t0) * 1000.0)
                break
    results["cold_sim_50ms_ttfb"] = _summarize(cold_ms)

    # 3. Simulated foreign DC delay (120 ms)
    fdc_ms: List[float] = []
    async def sim_foreign_dc(**_kwargs):
        await asyncio.sleep(0.12)
        return payload
    with patch("app.services.rust_bridge.rust_bridge.is_healthy", AsyncMock(return_value=True)), \
         patch("app.services.rust_bridge.rust_bridge.is_dc_authed", return_value=True), \
         patch("app.services.rust_bridge.rust_bridge.stream_chunk", side_effect=sim_foreign_dc), \
         patch.object(TelegramClientManager, "get_active_streaming_clients", AsyncMock(return_value=[client])), \
         patch.object(TelegramClientManager, "get_relay_channel_id", return_value=None):
        for i in range(max(3, iterations // 2)):
            stream_buffer.clear()
            stream_cache_service.clear_cache()
            t0 = time.perf_counter()
            async for _chunk in engine.stream_media(
                client=client, chat_id="bench_fdc", message_id=900 + i, start=0,
                length=chunk_sz, file_size=file_sz, is_media_player=True,
                clean_name="fdc.mp4", message=fake_msg,
            ):
                fdc_ms.append((time.perf_counter() - t0) * 1000.0)
                break
    results["foreign_dc_sim_120ms_ttfb"] = _summarize(fdc_ms)

    # 4. Fail-closed Rust-only VLC rejection
    fail_ms: List[float] = []
    with patch("app.services.rust_bridge.rust_bridge.is_healthy", AsyncMock(return_value=False)), \
         patch.object(TelegramClientManager, "get_active_streaming_clients", AsyncMock(return_value=[client])), \
         patch.object(TelegramClientManager, "get_relay_channel_id", return_value=None):
        for _ in range(iterations):
            stream_buffer.clear()
            stream_cache_service.clear_cache()
            t0 = time.perf_counter()
            try:
                async for _ in engine.stream_media(
                    client=client, chat_id="bench_fc", message_id=888, start=0,
                    length=chunk_sz, file_size=file_sz, is_media_player=True,
                    clean_name="fc.mp4", message=fake_msg,
                ):
                    pass
            except RustOnlyPlaybackError:
                fail_ms.append((time.perf_counter() - t0) * 1000.0)
    results["fail_closed_vlc_reject"] = _summarize(fail_ms)

    # 5. Rapid sequential seek cancellation
    cancel_ms: List[float] = []
    async def slow_rust(**_kwargs):
        await asyncio.sleep(2.0)
        return payload
    with patch("app.services.rust_bridge.rust_bridge.is_healthy", AsyncMock(return_value=True)), \
         patch("app.services.rust_bridge.rust_bridge.is_dc_authed", return_value=True), \
         patch("app.services.rust_bridge.rust_bridge.stream_chunk", side_effect=slow_rust), \
         patch.object(TelegramClientManager, "get_active_streaming_clients", AsyncMock(return_value=[client])), \
         patch.object(TelegramClientManager, "get_relay_channel_id", return_value=None):
        for s in range(max(3, iterations // 2)):
            gen_t0 = time.perf_counter()
            task = asyncio.create_task(
                engine.stream_media(
                    client=client, chat_id="bench_seek", message_id=999,
                    start=s * chunk_sz, length=chunk_sz, file_size=file_sz,
                    is_media_player=True, clean_name="seek.mp4", message=fake_msg,
                ).__anext__()
            )
            await asyncio.sleep(0.01)
            engine.abort_message_stream("bench_seek", 999)
            try:
                await asyncio.wait_for(task, timeout=1.0)
            except Exception:
                pass
            cancel_ms.append((time.perf_counter() - gen_t0) * 1000.0)
    results["rapid_seek_cancel"] = _summarize(cancel_ms)

    cur_mem, peak_mem = tracemalloc.get_traced_memory()
    tracemalloc.stop()
    return {
        "mode": "simulated",
        "iterations": iterations,
        "timestamp_utc": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime()),
        "memory_mb": {"current": round(cur_mem / 1e6, 2), "peak": round(peak_mem / 1e6, 2)},
        "metrics": results,
    }


def _probe_libvlc_events(url: str, timeout_s: float = 20.0) -> Dict[str, Any]:
    """Direct libVLC event monitor via ctypes (/usr/lib/libvlc.so.5).

    Measures real player lifecycle events separately from HTTP TTFB:
    opening, buffering_start, buffering_100, playing, vout_created,
    first_time_changed, seek_time_recovered, error.
    """
    import ctypes

    try:
        lib = ctypes.CDLL("libvlc.so.5")
    except OSError:
        return {"available": False, "reason": "libvlc.so.5 not found"}

    lib.libvlc_new.argtypes = [ctypes.c_int, ctypes.POINTER(ctypes.c_char_p)]
    lib.libvlc_new.restype = ctypes.c_void_p
    lib.libvlc_release.argtypes = [ctypes.c_void_p]
    lib.libvlc_media_new_location.argtypes = [ctypes.c_void_p, ctypes.c_char_p]
    lib.libvlc_media_new_location.restype = ctypes.c_void_p
    lib.libvlc_media_release.argtypes = [ctypes.c_void_p]
    lib.libvlc_media_player_new_from_media.argtypes = [ctypes.c_void_p]
    lib.libvlc_media_player_new_from_media.restype = ctypes.c_void_p
    lib.libvlc_media_player_play.argtypes = [ctypes.c_void_p]
    lib.libvlc_media_player_play.restype = ctypes.c_int
    lib.libvlc_media_player_stop.argtypes = [ctypes.c_void_p]
    lib.libvlc_media_player_release.argtypes = [ctypes.c_void_p]
    lib.libvlc_media_player_get_state.argtypes = [ctypes.c_void_p]
    lib.libvlc_media_player_get_state.restype = ctypes.c_int
    lib.libvlc_media_player_get_time.argtypes = [ctypes.c_void_p]
    lib.libvlc_media_player_get_time.restype = ctypes.c_int64
    lib.libvlc_media_player_set_time.argtypes = [ctypes.c_void_p, ctypes.c_int64]
    lib.libvlc_media_player_has_vout.argtypes = [ctypes.c_void_p]
    lib.libvlc_media_player_has_vout.restype = ctypes.c_uint

    t0 = time.perf_counter()
    args = (ctypes.c_char_p * 4)(b"--intf=dummy", b"--vout=dummy", b"--aout=dummy", b"--quiet")
    inst = lib.libvlc_new(4, args)
    if not inst:
        return {"available": False, "reason": "libvlc_new returned NULL"}
    media = lib.libvlc_media_new_location(inst, url.encode("utf-8"))
    player = lib.libvlc_media_player_new_from_media(media)
    events: Dict[str, float] = {}
    events["init_ms"] = round((time.perf_counter() - t0) * 1000.0, 2)

    try:
        lib.libvlc_media_player_play(player)
        deadline = time.perf_counter() + timeout_s
        while time.perf_counter() < deadline:
            st = lib.libvlc_media_player_get_state(player)
            now_ms = round((time.perf_counter() - t0) * 1000.0, 2)
            # libvlc_state_t: 1=Opening, 2=Buffering, 3=Playing, 4=Paused, 5=Stopped, 6=Ended, 7=Error
            if st == 1 and "opening_ms" not in events:
                events["opening_ms"] = now_ms
            elif st == 2 and "buffering_ms" not in events:
                events["buffering_ms"] = now_ms
            elif st == 3 and "playing_ms" not in events:
                events["playing_ms"] = now_ms
            elif st == 7:
                events["error_ms"] = now_ms
                break
            if lib.libvlc_media_player_has_vout(player) > 0 and "vout_ms" not in events:
                events["vout_ms"] = now_ms
            cur_t = lib.libvlc_media_player_get_time(player)
            if cur_t > 0 and "first_timeline_advance_ms" not in events:
                events["first_timeline_advance_ms"] = now_ms
                break
            time.sleep(0.02)
        lib.libvlc_media_player_stop(player)
    finally:
        lib.libvlc_media_player_release(player)
        lib.libvlc_media_release(media)
        lib.libvlc_release(inst)

    return {"available": True, "events_ms": events}


async def _run_live(
    base_url: str,
    stream_path: str,
    iterations: int,
    workload: str = "live",
    scenario: str = "all",
    rust_health_url: str = "http://127.0.0.1:8099/health",
) -> Dict[str, Any]:
    import httpx
    import resource
    from urllib.parse import urlencode

    url = base_url.rstrip("/") + "/" + stream_path.lstrip("/")
    headers: Dict[str, str] = {"User-Agent": "VLC/3.0.21 LibVLC/3.0.21"}
    token = os.getenv("TPOTG_BENCH_AUTH_TOKEN", "").strip()
    if token:
        headers["Authorization"] = f"Bearer {token}"

    stream_token = os.getenv("TPOTG_BENCH_STREAM_TOKEN", "").strip()
    vlc_url = f"{url}?{urlencode({'st': stream_token})}" if stream_token else url

    run_ts = time.strftime("%Y%m%dT%H%M%SZ", time.gmtime())
    run_id = f"{workload}-{run_ts}"
    ru_before = resource.getrusage(resource.RUSAGE_SELF)
    rust_before = _fetch_rust_health(rust_health_url)

    # Run libVLC BEFORE HTTP probes so HTTP probes never warm the subsequent cold VLC probe.
    libvlc_probe: Dict[str, Any] = {"available": False, "skipped": True}
    if scenario in ("all", "cold", "libvlc"):
        libvlc_probe = _probe_libvlc_events(vlc_url)

    ttfb_cold: List[float] = []
    ttfb_fwd: List[float] = []
    ttfb_back: List[float] = []
    ttfb_rapid: List[float] = []
    throughput_mbs_samples: List[float] = []

    if scenario in ("all", "cold", "warm", "seeks"):
        async with httpx.AsyncClient(timeout=30.0) as client:
            for _ in range(iterations):
                probes = []
                if scenario in ("all", "cold", "warm"):
                    probes.append(("cold", "bytes=0-524287", ttfb_cold))
                if scenario in ("all", "seeks"):
                    probes.append(("fwd", "bytes=10485760-11010047", ttfb_fwd))
                    probes.append(("back", "bytes=2097152-2621439", ttfb_back))
                for label, rng, bucket in probes:
                    t0 = time.perf_counter()
                    first_byte_ms = None
                    got_bytes = 0
                    async with client.stream("GET", url, headers={**headers, "Range": rng}) as resp:
                        if resp.status_code not in (200, 206):
                            raise RuntimeError(f"Live probe '{label}' returned HTTP {resp.status_code}")
                        async for chunk in resp.aiter_bytes():
                            if chunk:
                                if first_byte_ms is None:
                                    first_byte_ms = (time.perf_counter() - t0) * 1000.0
                                    bucket.append(first_byte_ms)
                                got_bytes += len(chunk)
                    elapsed_s = max(0.001, time.perf_counter() - t0)
                    if got_bytes > 0:
                        throughput_mbs_samples.append((got_bytes / (1024 * 1024)) / elapsed_s)
                if scenario in ("all", "seeks"):
                    for rng in ("bytes=1048576-1572863", "bytes=4194304-4718591", "bytes=8388608-8912895"):
                        t0 = time.perf_counter()
                        async with client.stream("GET", url, headers={**headers, "Range": rng}) as resp:
                            if resp.status_code not in (200, 206):
                                break
                            async for chunk in resp.aiter_bytes():
                                if chunk:
                                    ttfb_rapid.append((time.perf_counter() - t0) * 1000.0)
                                    break

    rust_after = _fetch_rust_health(rust_health_url)
    ru_after = resource.getrusage(resource.RUSAGE_SELF)
    metrics: Dict[str, Any] = {
        "live_initial_ttfb": _summarize(ttfb_cold),
        "live_forward_seek_ttfb": _summarize(ttfb_fwd),
        "live_backward_seek_ttfb": _summarize(ttfb_back),
        "live_rapid_seek_ttfb": _summarize(ttfb_rapid),
    }

    return {
        "mode": "live",
        "workload": workload,
        "scenario": scenario,
        "run_id": run_id,
        "iterations": iterations,
        "timestamp_utc": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime()),
        "metrics": metrics,
        "delivered_throughput_mbs": {
            "n": len(throughput_mbs_samples),
            "median": round(statistics.median(throughput_mbs_samples), 3) if throughput_mbs_samples else 0.0,
            "max": round(max(throughput_mbs_samples), 3) if throughput_mbs_samples else 0.0,
            "samples": [round(x, 3) for x in throughput_mbs_samples],
        },
        "libvlc_events": libvlc_probe,
        "rust_health_delta": _diff_rust_health(rust_before, rust_after),
        "bench_process_resources": {
            "cpu_user_s": round(ru_after.ru_utime - ru_before.ru_utime, 3),
            "cpu_sys_s": round(ru_after.ru_stime - ru_before.ru_stime, 3),
            "max_rss_mb": round(ru_after.ru_maxrss / 1024.0, 2),
        },
    }


def _write_outputs(report: Dict[str, Any], out_dir: Path) -> None:
    out_dir.mkdir(parents=True, exist_ok=True)
    workload = str(report.get("workload") or report["mode"])
    stem = f"bench_{workload}"
    run_id = report.get("run_id")
    targets = [out_dir / stem]
    if run_id:
        runs_dir = out_dir / "runs"
        runs_dir.mkdir(parents=True, exist_ok=True)
        targets.append(runs_dir / str(run_id))

    lines = [
        f"# TPot.G Streaming Benchmark ({workload})",
        "",
        f"- Run ID: `{run_id or stem}`",
        f"- Timestamp (UTC): `{report['timestamp_utc']}`",
        f"- Iterations: `{report['iterations']}`",
    ]
    if "memory_mb" in report:
        lines.append(f"- Memory (MB): current `{report['memory_mb']['current']}`, peak `{report['memory_mb']['peak']}`")
    if "delivered_throughput_mbs" in report:
        dt = report["delivered_throughput_mbs"]
        lines.append(f"- Delivered throughput (MB/s): median `{dt['median']}`, max `{dt['max']}` (`n={dt['n']}`)")
    lines.extend(["", "| Metric | n | Min (ms) | Median (ms) | P95 (ms) | Max (ms) |", "| --- | ---: | ---: | ---: | ---: | ---: |"])
    for k, v in report["metrics"].items():
        lines.append(f"| `{k}` | {v['n']} | {v.get('min_ms', 0.0)} | {v['median_ms']} | {v['p95_ms']} | {v['max_ms']} |")
    md_text = "\n".join(lines) + "\n"
    json_text = json.dumps(report, indent=2)

    for base in targets:
        base.with_suffix(".json").write_text(json_text, encoding="utf-8")
        with base.with_suffix(".csv").open("w", newline="", encoding="utf-8") as f:
            writer = csv.writer(f)
            writer.writerow(["metric", "n", "min_ms", "median_ms", "p95_ms", "max_ms", "percentile_method"])
            for k, v in report["metrics"].items():
                writer.writerow([k, v["n"], v.get("min_ms", 0.0), v["median_ms"], v["p95_ms"], v["max_ms"], v.get("percentile_method", "nearest-rank")])
        base.with_suffix(".md").write_text(md_text, encoding="utf-8")


def _auto_discover_stream_path(target: str) -> str:
    """Finds a matching benchmark stream path from backend/data/history.db (read-only).

    Never prints chat_id, message_id, URL, or credentials.
    """
    import sqlite3
    from urllib.parse import quote

    db = ROOT / "backend" / "data" / "history.db"
    if not db.exists():
        raise RuntimeError("backend/data/history.db not found for --auto-discover")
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
            fn_l = fn.lower()
            if target == "cmc" and "celebrity master chef" in fn_l and 500 * 1024 * 1024 < sz < 1000 * 1024 * 1024:
                return f"/dl/{quote(str(cid))}/{int(mid)}/{quote(fn)}"
            if target == "control" and "the court" in fn_l and 500 * 1024 * 1024 < sz < 800 * 1024 * 1024:
                return f"/dl/{quote(str(cid))}/{int(mid)}/{quote(fn)}"
    raise RuntimeError(f"No matching media found in cinema_videos_cache for target={target!r}")


def main() -> int:
    parser = argparse.ArgumentParser(description="TPot.G streaming & VLC benchmark harness")
    parser.add_argument("--mode", choices=["simulated", "live"], default="simulated")
    parser.add_argument("--iterations", type=int, default=10)
    parser.add_argument("--base-url", default="http://127.0.0.1:8088")
    parser.add_argument("--stream-path", default="", help="Relative authorized /dl/... or /stream/... path for live mode")
    parser.add_argument("--auto-discover", choices=["cmc", "control"], default="", help="Auto-pick Celebrity MasterChef or control MKV from history.db (read-only)")
    parser.add_argument("--workload", default="", help="Workload label for separate output files (defaults to --auto-discover or mode)")
    parser.add_argument("--scenario", choices=["all", "cold", "warm", "seeks", "libvlc"], default="all")
    parser.add_argument("--rust-health-url", default="http://127.0.0.1:8099/health")
    parser.add_argument("--out-dir", default="implementation/benchmarks")
    args = parser.parse_args()

    if args.mode == "live":
        stream_path = args.stream_path
        if args.auto_discover:
            stream_path = _auto_discover_stream_path(args.auto_discover)
        if not stream_path or "<" in stream_path or ">" in stream_path:
            print("ERROR: Provide a real --stream-path or use --auto-discover {cmc,control}", file=sys.stderr)
            return 2
        workload = args.workload or args.auto_discover or "live"
        report = asyncio.run(
            _run_live(
                args.base_url,
                stream_path,
                args.iterations,
                workload=workload,
                scenario=args.scenario,
                rust_health_url=args.rust_health_url,
            )
        )
    else:
        report = asyncio.run(_run_simulated(args.iterations))
        report["workload"] = args.workload or "simulated"
        report["run_id"] = f"{report['workload']}-{time.strftime('%Y%m%dT%H%M%SZ', time.gmtime())}"

    out_dir = Path(args.out_dir)
    _write_outputs(report, out_dir)
    print(f"Wrote benchmark results to {out_dir}/bench_{report['workload']}.{{json,csv,md}} (run_id={report.get('run_id')})")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
