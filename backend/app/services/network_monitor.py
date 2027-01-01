import socket
import asyncio
import logging
import time
from typing import Optional, Callable, List, Dict, Any

from app.telegram_client import TelegramClientManager, sender_pool
from app.services.queue_manager import queue_manager
from app.services.network_service import NetworkService

logger = logging.getLogger("network_monitor")

RTMGRP_LINK = 0x1
RTMGRP_NOTIFY = 0x2
RTMGRP_NEIGH = 0x4
RTMGRP_TC = 0x8
RTMGRP_IPV4_IFADDR = 0x10
RTMGRP_IPV4_MROUTE = 0x20
RTMGRP_IPV4_ROUTE = 0x40
RTMGRP_IPV4_RULE = 0x80
RTMGRP_IPV6_IFADDR = 0x100
RTMGRP_IPV6_MROUTE = 0x200
RTMGRP_IPV6_ROUTE = 0x400

class NetworkMonitor:
    def __init__(self):
        self._sock: Optional[socket.socket] = None
        self._loop: Optional[asyncio.AbstractEventLoop] = None
        self._is_online: bool = True
        self._debounce_task: Optional[asyncio.Task] = None
        self._poll_task: Optional[asyncio.Task] = None
        self._self_heal_task: Optional[asyncio.Task] = None
        self._listeners: List[Callable[[bool, Dict[str, Any]], Any]] = []
        self._network_service = NetworkService()
        self._running: bool = False
        self._last_transition_at: Optional[float] = None
        self._offline_since: Optional[float] = None
        self._downtime_seconds: float = 0.0
        self._last_error: Optional[str] = None
        self._probe_latency_ms: Optional[float] = None
        self._last_checked_at: Optional[float] = None
        self._last_reason: str = "init"
        self._recovery_lock: Optional[asyncio.Lock] = None
        self._last_carrier_down_log_mono: float = 0.0
        self._carrier_down_log_debounce_s: float = 5.0

    def _get_recovery_lock(self) -> asyncio.Lock:
        if self._recovery_lock is None:
            self._recovery_lock = asyncio.Lock()
        return self._recovery_lock

    @property
    def is_online(self) -> bool:
        return self._is_online

    def add_listener(self, fn: Callable[[bool, Dict[str, Any]], Any]):
        self._listeners.append(fn)

    def check_connectivity(self) -> bool:
        """
        Real internet reachability probe using short TCP connects (1.0s timeout).
        Avoids UDP connect() false positives where a local route exists with no upstream internet.
        """
        targets = [
            ("1.1.1.1", 443),
            ("8.8.8.8", 53),
            ("1.1.1.1", 80),
        ]
        last_err: Optional[str] = None
        start_all = time.monotonic()
        for host, port in targets:
            t0 = time.monotonic()
            try:
                with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as s:
                    s.settimeout(1.0)
                    s.connect((host, port))
                    self._probe_latency_ms = round((time.monotonic() - t0) * 1000.0, 2)
                    self._last_error = None
                    self._last_checked_at = time.time()
                    return True
            except Exception as exc:
                last_err = f"{host}:{port} {type(exc).__name__}: {exc}"
                continue
        self._probe_latency_ms = round((time.monotonic() - start_all) * 1000.0, 2)
        self._last_error = last_err or "all connectivity probes failed"
        self._last_checked_at = time.time()
        return False

    def start(self, loop: Optional[asyncio.AbstractEventLoop] = None):
        if self._running:
            return
        self._running = True
        self._loop = loop or asyncio.get_running_loop()
        self._is_online = self.check_connectivity()
        self._last_transition_at = time.time()
        if not self._is_online:
            self._offline_since = time.monotonic()
            self._last_reason = "offline_at_start"
        else:
            self._last_reason = "online_at_start"

        has_netlink = hasattr(socket, "AF_NETLINK") and hasattr(socket, "NETLINK_ROUTE")
        netlink_started = False

        # prefer linux netlink for instant link-drop events; poll on mac/windows or restricted containers
        if has_netlink:
            try:
                self._sock = socket.socket(socket.AF_NETLINK, socket.SOCK_RAW, socket.NETLINK_ROUTE)
                self._sock.setblocking(False)
                groups = RTMGRP_LINK | RTMGRP_IPV4_IFADDR | RTMGRP_IPV4_ROUTE | RTMGRP_IPV6_IFADDR
                self._sock.bind((0, groups))
                self._loop.add_reader(self._sock.fileno(), self._on_netlink_event)
                netlink_started = True
                logger.info("NetworkMonitor: Linux Netlink route watcher initialized (zero-latency carrier/route detection).")
            except Exception as e:
                logger.warning(f"NetworkMonitor: Netlink socket binding failed ({e}). Falling back to active socket polling.")
                if self._sock:
                    try:
                        self._sock.close()
                    except Exception:
                        pass
                    self._sock = None

        if not netlink_started:
            self._poll_task = self._loop.create_task(self._poll_loop())
            logger.info("NetworkMonitor: Active socket polling fallback initialized.")
        else:
            self._self_heal_task = self._loop.create_task(self._self_heal_loop())

    def stop(self):
        self._running = False
        if self._sock and self._loop:
            try:
                self._loop.remove_reader(self._sock.fileno())
            except Exception:
                pass
            try:
                self._sock.close()
            except Exception:
                pass
            self._sock = None

        if self._debounce_task and not self._debounce_task.done():
            self._debounce_task.cancel()

        if self._poll_task and not self._poll_task.done():
            self._poll_task.cancel()

        if self._self_heal_task and not self._self_heal_task.done():
            self._self_heal_task.cancel()

    def _on_netlink_event(self):
        try:
            while True:
                data = self._sock.recv(4096)
                if not data:
                    break
        except BlockingIOError:
            pass
        except Exception as e:
            logger.debug(f"NetworkMonitor: Netlink drain error: {e}")

        self._trigger_debounced_check()

    def _trigger_debounced_check(self):
        if self._debounce_task and not self._debounce_task.done():
            self._debounce_task.cancel()
        if self._loop and self._running:
            self._debounce_task = self._loop.create_task(self._debounced_eval())

    async def _debounced_eval(self):
        try:
            await asyncio.sleep(0.3)
            current_online = await asyncio.to_thread(self.check_connectivity)
            if current_online != self._is_online:
                await self._handle_state_transition(current_online)
        except asyncio.CancelledError:
            pass
        except Exception as e:
            logger.debug(f"NetworkMonitor: Debounced eval error: {e}")

    async def _self_heal_check(self):
        """Lightweight check: if online but Telegram sender is disconnected/broken, heal it."""
        if not self._is_online:
            return
        client = getattr(TelegramClientManager, "_client", None)
        if client is None:
            return
        try:
            is_conn = bool(client.is_connected())
        except Exception:
            is_conn = False
        sender = getattr(client, "_sender", None)
        broken = TelegramClientManager._is_sender_broken(sender)
        if not is_conn or broken:
            logger.warning(
                "NetworkMonitor: Self-heal detected Telegram client issue "
                f"(connected={is_conn}, sender_broken={broken}). Triggering fast reconnect."
            )
            try:
                TelegramClientManager.reset_reconnect_backoff()
                await TelegramClientManager.ensure_connected(timeout=8.0)
            except Exception as exc:
                logger.debug(f"NetworkMonitor: Self-heal reconnect notice: {exc}")

    async def _self_heal_loop(self):
        """Periodic reachability + Telegram sender health check (catches carrier-up-but-no-internet)."""
        while self._running:
            try:
                await asyncio.sleep(10.0)
                lock = self._get_recovery_lock()
                if lock.locked():
                    continue
                current_online = await asyncio.to_thread(self.check_connectivity)
                if lock.locked():
                    continue
                async with lock:
                    if current_online != self._is_online:
                        await self._handle_state_transition(current_online)
                    elif current_online:
                        await self._self_heal_check()
            except asyncio.CancelledError:
                break
            except Exception as e:
                logger.debug(f"NetworkMonitor: Self-heal loop notice: {e}")

    async def _poll_loop(self):
        while self._running:
            try:
                await asyncio.sleep(2.5)
                lock = self._get_recovery_lock()
                if lock.locked():
                    continue
                current_online = await asyncio.to_thread(self.check_connectivity)
                if lock.locked():
                    continue
                async with lock:
                    if current_online != self._is_online:
                        await self._handle_state_transition(current_online)
                    elif current_online:
                        await self._self_heal_check()
            except asyncio.CancelledError:
                break
            except Exception as e:
                logger.debug(f"NetworkMonitor: Poll loop notice: {e}")

    async def _run_fast_recovery(self):
        """Parallelized fast recovery sequence after connectivity returns or manual trigger."""
        try:
            await sender_pool.disconnect_all()
        except Exception as pe:
            logger.debug(f"NetworkMonitor: Post-reconnect sender pool refresh notice: {pe}")

        try:
            from app.services.connection_recovery import connection_recovery_manager
            await connection_recovery_manager.notify_network_changed(True, reason="reconnected")
        except Exception:
            pass

        TelegramClientManager.reset_reconnect_backoff()

        async def _reconnect_primary():
            try:
                await TelegramClientManager.ensure_connected(timeout=10.0)
            except Exception as ce:
                logger.debug(f"NetworkMonitor: Reconnect primary client notice: {ce}")

        async def _reconnect_secondary():
            try:
                if await TelegramClientManager.is_secondary_authorized():
                    sec_client = await TelegramClientManager.get_secondary_client()
                    if sec_client is not None:
                        sender = getattr(sec_client, "_sender", None)
                        if not sec_client.is_connected() or TelegramClientManager._is_sender_broken(sender):
                            await TelegramClientManager._reset_client_sender_state(sec_client)
                            await sec_client.connect()
            except Exception as se:
                logger.debug(f"NetworkMonitor: Reconnect secondary client notice: {se}")

        await asyncio.gather(_reconnect_primary(), _reconnect_secondary(), return_exceptions=True)

        try:
            from app.services.rust_bridge import rust_bridge
            from app.task_utils import spawn_background_task
            rust_bridge.on_network_reconnected()

            async def _reg_and_prewarm():
                await rust_bridge.ensure_sessions_registered()
                prewarm_fn = getattr(rust_bridge, "prewarm_healthy_accounts", None)
                if callable(prewarm_fn):
                    prewarm_fn(dcs=(2, 4))

            spawn_background_task(_reg_and_prewarm(), name="netmon_rust_reg", task_logger=logger)
        except Exception:
            pass

        queue_manager.resume_all_tasks()

        try:
            from app.services.stream_engine import stream_engine
            from app.task_utils import spawn_background_task
            spawn_background_task(stream_engine.on_network_restored(), name="netmon_stream_recover", task_logger=logger)
        except Exception:
            pass

        try:
            from app.services.telegram_sync import telegram_sync_service
            from app.task_utils import spawn_background_task
            spawn_background_task(
                telegram_sync_service.on_network_restored(),
                name="netmon_sync_recover",
                task_logger=logger,
            )
        except Exception as sye:
            logger.debug(f"NetworkMonitor: Sync catch-up recovery notice: {sye}")

    async def _handle_state_transition(self, new_online: bool):
        now_ts = time.time()
        now_mono = time.monotonic()
        self._is_online = new_online
        self._last_transition_at = now_ts
        if not new_online:
            self._offline_since = now_mono
            self._last_reason = "carrier_down"
        else:
            if self._offline_since is not None:
                self._downtime_seconds = round(max(0.0, now_mono - self._offline_since), 2)
                self._offline_since = None
            self._last_reason = "reconnected"

        lan_ip = self._network_service.get_local_ip() if new_online else "127.0.0.1"

        from app.socket_handlers import sio

        if not new_online:
            if (now_mono - self._last_carrier_down_log_mono) >= self._carrier_down_log_debounce_s:
                self._last_carrier_down_log_mono = now_mono
                logger.warning(
                    "NetworkMonitor: Network interface disconnected / carrier down. "
                    "Freezing in-flight transfers and purging stale MTProto sockets."
                )
            else:
                logger.debug("NetworkMonitor: Debounced duplicate carrier-down purge log.")
            queue_manager.pause_all_tasks()
            try:
                await sender_pool.disconnect_all()
            except Exception as pe:
                logger.debug(f"NetworkMonitor: Sender pool purge notice: {pe}")

            try:
                from app.services.connection_recovery import connection_recovery_manager
                await connection_recovery_manager.notify_network_changed(False, reason="carrier_down")
            except Exception:
                pass

            try:
                from app.services.rust_bridge import rust_bridge
                rust_bridge.invalidate_dc_auth()
                rust_bridge.trip_circuit(15.0)
            except Exception:
                pass

            payload = {"online": False, "reason": "carrier_down", "ip": "127.0.0.1"}
            try:
                await sio.emit("network:status", payload)
            except Exception:
                pass

            for fn in self._listeners:
                try:
                    res = fn(False, payload)
                    if asyncio.iscoroutine(res):
                        await res
                except Exception:
                    pass
        else:
            logger.info(
                f"NetworkMonitor: Network interface reconnected (LAN IP: {lan_ip}). "
                f"Reconnecting Telegram MTProto and resuming transfers."
            )
            await self._run_fast_recovery()

            payload = {"online": True, "reason": "reconnected", "ip": lan_ip}
            try:
                await sio.emit("network:status", payload)
            except Exception:
                pass

            for fn in self._listeners:
                try:
                    res = fn(True, payload)
                    if asyncio.iscoroutine(res):
                        await res
                except Exception:
                    pass

    async def get_diagnostics(self, probe: bool = False) -> Dict[str, Any]:
        """Fast diagnostics snapshot (< 1s) for UI health panel and manual reconnect feedback."""
        if probe:
            current = await asyncio.to_thread(self.check_connectivity)
            if current != self._is_online:
                await self._handle_state_transition(current)

        lan_ip = self._network_service.get_local_ip() if self._is_online else "127.0.0.1"
        tg_diag = TelegramClientManager.get_connection_diagnostics()

        rust_healthy = False
        rust_url = ""
        try:
            from app.services.rust_bridge import rust_bridge
            rust_url = str(getattr(rust_bridge, "base_url", "") or getattr(rust_bridge, "_base_url", "") or "")
            rust_status = await asyncio.wait_for(rust_bridge.get_status(), timeout=0.5)
            if isinstance(rust_status, dict):
                rust_healthy = bool(rust_status.get("healthy") or rust_status.get("ok") or rust_status.get("status") == "ok")
        except Exception:
            rust_healthy = False

        downtime = self._downtime_seconds
        if not self._is_online and self._offline_since is not None:
            downtime = round(max(0.0, time.monotonic() - self._offline_since), 2)

        return {
            "online": bool(self._is_online),
            "reason": self._last_reason,
            "lan_ip": lan_ip,
            "backend_ok": True,
            "telegram_connected": bool(tg_diag.get("telegram_connected")),
            "telegram_state": tg_diag.get("telegram_state", "UNKNOWN"),
            "telegram_reconnect_attempts": int(tg_diag.get("telegram_reconnect_attempts", 0)),
            "telegram_last_error": tg_diag.get("telegram_last_error") or self._last_error,
            "rust_healthy": rust_healthy,
            "rust_url": rust_url,
            "active_accounts": int(tg_diag.get("active_accounts", 0)),
            "last_transition_at": self._last_transition_at,
            "downtime_seconds": downtime,
            "probe_latency_ms": self._probe_latency_ms,
            "checked_at": self._last_checked_at or time.time(),
        }

    async def force_reconnect(self) -> Dict[str, Any]:
        """Trigger an immediate fast recovery cycle and return updated diagnostics."""
        async with self._get_recovery_lock():
            online = await asyncio.to_thread(self.check_connectivity)
            now_ts = time.time()
            now_mono = time.monotonic()
            prev_online = self._is_online
            self._is_online = online
            self._last_transition_at = now_ts
            if online:
                if self._offline_since is not None:
                    self._downtime_seconds = round(max(0.0, now_mono - self._offline_since), 2)
                    self._offline_since = None
                self._last_reason = "manual_reconnect" if prev_online else "reconnected"
                await self._run_fast_recovery()
            else:
                if self._offline_since is None:
                    self._offline_since = now_mono
                self._last_reason = "carrier_down"

            lan_ip = self._network_service.get_local_ip() if online else "127.0.0.1"
            try:
                from app.socket_handlers import sio
                await sio.emit(
                    "network:status",
                    {
                        "online": online,
                        "reason": self._last_reason,
                        "ip": lan_ip,
                    },
                )
            except Exception:
                pass
            return await self.get_diagnostics(probe=False)

network_monitor = NetworkMonitor()
