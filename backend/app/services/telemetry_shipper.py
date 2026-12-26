"""Anonymous crash/error telemetry shipper for the TPot.G backend.

Contract (matches workers/telemetry/worker.js):
  POST <endpoint>  (default: https://tpotg-telemetry.nandhaalagesan.workers.dev/v1/logs)
  Body: {
    "install_id": "<uuid4>",
    "platform": "backend",
    "app_version": "<VERSION>",
    "logs": [{ "ts_ms", "level", "component", "error_code?", "message", "stack?", "meta?" }],
    "context_info": [{ "ts_ms", "component", "message" }]
  }

Privacy guarantees:
- Strict PII/secret scrubbing before buffering and before transmission.
- Opt-out via env TG_TELEMETRY_ENABLED ("0"/"false"/"off") or set_enabled(False).
- Anonymous UUID4 install_id stored separately from user sessions.
- Non-blocking background flush with short timeout (<= 4s); all failures swallowed.
"""

from __future__ import annotations

import atexit
from collections import deque
import json
import logging
import os
from pathlib import Path
import re
import sys
import tempfile
import threading
import time
import traceback
from typing import Any, Callable, Deque, Dict, List, Optional, Tuple
import urllib.error
import urllib.request
import uuid

DEFAULT_ENDPOINT = "https://tpotg-telemetry.nandhaalagesan.workers.dev/v1/logs"
MAX_CONTEXT_INFO = 30
MAX_PENDING_LOGS = 50
MAX_MESSAGE_LEN = 512
MAX_STACK_LEN = 2048
MAX_COMPONENT_LEN = 128
MAX_ERROR_CODE_LEN = 128
MAX_PAYLOAD_BYTES = 60 * 1024  # stay safely under worker's 64 KB cap
HTTP_TIMEOUT_SECS = 4.0
DEFAULT_FLUSH_INTERVAL_SECS = 10.0

_FALSE_VALUES = frozenset({"0", "false", "off", "no"})

_INSTALL_ID_FILENAME = "telemetry_install_id"
_PREFS_FILENAME = "telemetry_prefs.json"

_SELF_LOGGER_PREFIXES = (
    "app.services.telemetry_shipper",
    "telemetry_shipper",
)

# Meta keys that are always dropped (case-insensitive) because they may carry PII/filenames/secrets.
BLOCKED_META_KEYS = frozenset(
    {
        "filename",
        "file_name",
        "filepath",
        "file_path",
        "path",
        "title",
        "media_title",
        "caption",
        "phone",
        "phone_number",
        "mobile",
        "email",
        "username",
        "first_name",
        "last_name",
        "full_name",
        "chat_id",
        "user_id",
        "peer_id",
        "channel_id",
        "group_id",
        "sender_id",
        "token",
        "bot_token",
        "access_token",
        "refresh_token",
        "playback_token",
        "session_token",
        "api_hash",
        "api_id",
        "api_key",
        "session",
        "session_string",
        "tg_session",
        "tg_session_string",
        "auth_key",
        "authorization",
        "cookie",
        "set_cookie",
        "set-cookie",
        "password",
        "secret",
        "stream_url",
        "url",
        "query",
        "ip",
        "ip_address",
        "address",
        "message_text",
        "text",
        "body",
        "grant",
    }
)

# --- Compiled PII / secret redaction patterns (order matters) ---

# Telegram bot token: 6-12 digit bot id, colon, 30-50 char secret
_BOT_TOKEN_RE = re.compile(r"\b\d{6,12}:[A-Za-z0-9_-]{30,50}\b")

# JWT tokens (header.payload.signature)
_JWT_RE = re.compile(r"\beyJ[A-Za-z0-9_-]{10,}\.[A-Za-z0-9_-]{10,}\.[A-Za-z0-9_-]{10,}\b")

# Authorization: Bearer <token>
_BEARER_RE = re.compile(r"(Bearer\s+)\S+", re.IGNORECASE)

# Explicit header values
_HEADER_RE = re.compile(
    r"((?:Authorization|Cookie|Set-Cookie|X-API-Key|X-Device-Token)\s*[:=]\s*)[^\r\n,]+",
    re.IGNORECASE,
)

# Query parameters carrying secrets/tokens/grants
_QUERY_SECRET_RE = re.compile(
    r"([?&](?:token|playback_token|grant|apiKey|api_key|key|secret|auth|"
    r"access_token|session_token|tg_session|tg_api_token|tg_device_token|"
    r"bot_token|password|sig|signature|hash|file_id)=)[^&\s\"'<>]+",
    re.IGNORECASE,
)

# Stream URLs or any URL with userinfo or query string
_URL_USERINFO_RE = re.compile(r"(https?://)[^@\s\"'<>]+@", re.IGNORECASE)
_STREAM_URL_RE = re.compile(
    r"https?://[^\s\"'<>]*(?:stream|playback|proxy|download|hls|m3u8|mp4|mkv|\?)[^\s\"'<>]*",
    re.IGNORECASE,
)

# Key=value / key: value secrets including api_hash, session strings, cookies, etc.
_KV_SECRET_RE = re.compile(
    r"((?:tg_api_hash|api[_-]?hash|tg_session_string(?:_2)?|session_string(?:_2)?|"
    r"tg_session|tg_api_token|tg_device_token|auth_key|bot_token|access_token|"
    r"refresh_token|playback_token|session_token|api[_-]?key|password|secret|"
    r"client_secret|admin_token|token|grant)\s*[:=]\s*[\"']?)[^\s\"',}&]+",
    re.IGNORECASE,
)

# Standalone 32-hex API hash (only when labeled or 32-hex surrounded by non-hex)
_HEX32_RE = re.compile(r"(?<![A-Fa-z0-9])[a-f0-9]{32}(?![A-Fa-z0-9])")

# Email addresses
_EMAIL_RE = re.compile(r"\b[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}\b")

# Labeled chat/user/peer/channel/group/sender IDs (including negative channel IDs like -1001234567890)
_ID_KV_RE = re.compile(
    r"((?:chat|user|peer|from|channel|group|sender|owner|target|account)[_-]?id"
    r"\s*[:=]\s*[\"']?)-?\d+",
    re.IGNORECASE,
)

# Labeled phone numbers
_PHONE_KV_RE = re.compile(
    r"((?:phone(?:_number)?|mobile|tel)\s*[:=]\s*[\"']?)\+?[\d\s().-]{7,20}",
    re.IGNORECASE,
)

# International phone numbers starting with '+'
_INTL_PHONE_RE = re.compile(
    r"(?<!\w)\+\d{1,3}[\s.-]?(?:\(?\d{2,5}\)?[\s.-]?)?\d{3,5}[\s.-]?\d{3,5}(?!\w)"
)

# Formatted US/local-style phone numbers like (555) 123-4567 or 555-123-4567
_LOCAL_PHONE_RE = re.compile(
    r"(?<!\w)(?:\(\d{3}\)|\d{3})[\s.-]\d{3}[\s.-]\d{4}(?!\w)"
)

# Bare long numeric IDs (10-15 digits, typical Telegram user/chat IDs or phones)
_LONG_DIGITS_RE = re.compile(r"(?<![A-Za-z0-9_])-?\d{10,15}(?![A-Za-z0-9_])")

# Absolute Unix & Windows paths
_UNIX_PATH_RE = re.compile(
    r"(?<![A-Za-z0-9_])/(?:home|Users|root|var|tmp|opt|etc|mnt|media|srv|private|data)/[^\s\"'<>|:,;)\]]+"
)
_WIN_PATH_RE = re.compile(r"\b[A-Za-z]:\\[^\s\"'<>|:,;)\]]+")


def scrub_text(text: str, max_len: int = MAX_MESSAGE_LEN) -> str:
    """Strictly redact PII, tokens, credentials, IDs, URLs, and absolute paths."""
    if not text:
        return ""
    out = str(text)
    out = _BOT_TOKEN_RE.sub("[REDACTED_BOT_TOKEN]", out)
    out = _JWT_RE.sub("[REDACTED_JWT]", out)
    out = _BEARER_RE.sub(r"\1[REDACTED]", out)
    out = _HEADER_RE.sub(r"\1[REDACTED]", out)
    out = _QUERY_SECRET_RE.sub(r"\1[REDACTED]", out)
    out = _URL_USERINFO_RE.sub(r"\1[REDACTED]@", out)
    out = _STREAM_URL_RE.sub("[REDACTED_URL]", out)
    out = _KV_SECRET_RE.sub(r"\1[REDACTED]", out)
    out = _HEX32_RE.sub("[REDACTED_HASH]", out)
    out = _EMAIL_RE.sub("[REDACTED_EMAIL]", out)
    out = _ID_KV_RE.sub(r"\1[REDACTED_ID]", out)
    out = _PHONE_KV_RE.sub(r"\1[REDACTED_PHONE]", out)
    out = _INTL_PHONE_RE.sub("[REDACTED_PHONE]", out)
    out = _LOCAL_PHONE_RE.sub("[REDACTED_PHONE]", out)
    out = _LONG_DIGITS_RE.sub("[REDACTED_ID]", out)
    out = _WIN_PATH_RE.sub("[REDACTED_PATH]", out)
    out = _UNIX_PATH_RE.sub("[REDACTED_PATH]", out)
    out = out.strip()
    if max_len > 0 and len(out) > max_len:
        out = out[: max_len - 3] + "..."
    return out


def scrub_meta(meta: Optional[Dict[str, Any]]) -> Optional[Dict[str, Any]]:
    """Drop blocked keys and recursively scrub string values from metadata."""
    if not meta or not isinstance(meta, dict):
        return None
    cleaned: Dict[str, Any] = {}
    for raw_k, raw_v in meta.items():
        k = str(raw_k).strip()
        if not k or k.lower() in BLOCKED_META_KEYS:
            continue
        k_lower = k.lower()
        if any(
            frag in k_lower
            for frag in (
                "filename",
                "file_name",
                "filepath",
                "file_path",
                "token",
                "secret",
                "password",
                "api_hash",
                "session",
                "cookie",
                "phone",
                "email",
                "chat_id",
                "user_id",
                "stream_url",
            )
        ):
            continue
        if isinstance(raw_v, str):
            cleaned[k] = scrub_text(raw_v, max_len=256)
        elif isinstance(raw_v, (bool, int, float)):
            cleaned[k] = raw_v
        elif isinstance(raw_v, dict):
            nested = scrub_meta(raw_v)
            if nested:
                cleaned[k] = nested
        elif isinstance(raw_v, (list, tuple)):
            items: List[Any] = []
            for item in raw_v[:10]:
                if isinstance(item, str):
                    items.append(scrub_text(item, max_len=128))
                elif isinstance(item, (bool, int, float)):
                    items.append(item)
            if items:
                cleaned[k] = items
    return cleaned or None


def read_app_version() -> str:
    """Read VERSION file from repo root or bundle, falling back cleanly."""
    candidates: List[Path] = []
    try:
        from app.config import ROOT_DIR, BACKEND_DIR

        candidates.extend([ROOT_DIR / "VERSION", BACKEND_DIR / "VERSION"])
    except Exception:
        pass
    here = Path(__file__).resolve()
    candidates.extend([here.parents[3] / "VERSION", here.parents[2] / "VERSION"])

    for path in candidates:
        try:
            if path.is_file():
                val = path.read_text(encoding="utf-8", errors="ignore").strip()
                if val:
                    return val[:64]
        except Exception:
            continue
    return "0.0.0-dev"


def _resolve_data_dir() -> Optional[Path]:
    """Return backend DATA_DIR if importable, never raising."""
    try:
        from app.config import DATA_DIR

        return Path(DATA_DIR)
    except Exception:
        return None


def _atomic_write_text(target: Path, content: str) -> None:
    target.parent.mkdir(parents=True, exist_ok=True)
    fd, tmp_name = tempfile.mkstemp(prefix=f".{target.name}.tmp.", dir=str(target.parent))
    tmp_path = Path(tmp_name)
    try:
        with os.fdopen(fd, "w", encoding="utf-8") as f:
            f.write(content)
        try:
            os.chmod(tmp_path, 0o600)
        except Exception:
            pass
        os.replace(tmp_path, target)
    except Exception:
        try:
            tmp_path.unlink(missing_ok=True)
        except Exception:
            pass
        raise


def _env_telemetry_enabled() -> Optional[bool]:
    raw = os.getenv("TG_TELEMETRY_ENABLED")
    if raw is None or raw.strip() == "":
        return None
    return raw.strip().lower() not in _FALSE_VALUES


def _is_test_mode() -> bool:
    return (
        os.getenv("TG_TEST_MODE") == "1"
        or "PYTEST_CURRENT_TEST" in os.environ
        or "pytest" in sys.modules
    )


def get_endpoint() -> str:
    custom = os.getenv("TG_TELEMETRY_ENDPOINT", "").strip()
    return custom or DEFAULT_ENDPOINT


def _default_http_post(url: str, payload_bytes: bytes, timeout: float) -> Tuple[int, str]:
    req = urllib.request.Request(
        url,
        data=payload_bytes,
        headers={
            "Content-Type": "application/json",
            "User-Agent": "tpotg-backend-telemetry/1.0",
        },
        method="POST",
    )
    with urllib.request.urlopen(req, timeout=timeout) as resp:
        status = getattr(resp, "status", 200)
        body = resp.read(512).decode("utf-8", errors="ignore")
        return int(status), body


TransportFn = Callable[[str, bytes, float], Tuple[int, str]]


class TelemetryShipper:
    """Thread-safe anonymous telemetry buffer and non-blocking HTTP shipper."""

    def __init__(
        self,
        *,
        data_dir: Optional[Path] = None,
        endpoint: Optional[str] = None,
        app_version: Optional[str] = None,
        transport: Optional[TransportFn] = None,
        flush_interval: float = DEFAULT_FLUSH_INTERVAL_SECS,
        auto_start_worker: bool = False,
        register_atexit: bool = False,
    ) -> None:
        self._lock = threading.Lock()
        self._data_dir = data_dir
        self._explicit_endpoint = endpoint
        self._app_version = app_version or read_app_version()
        self._transport: TransportFn = transport or _default_http_post
        self._flush_interval = max(1.0, float(flush_interval))

        self._context_info: Deque[Dict[str, Any]] = deque(maxlen=MAX_CONTEXT_INFO)
        self._pending_logs: Deque[Dict[str, Any]] = deque(maxlen=MAX_PENDING_LOGS)

        self._install_id: Optional[str] = None
        self._enabled_override: Optional[bool] = None
        self._prefs_loaded = False

        self._stop_event = threading.Event()
        self._flush_event = threading.Event()
        self._worker_thread: Optional[threading.Thread] = None
        self._flushing = False

        if auto_start_worker:
            self.start()
        if register_atexit:
            atexit.register(self.flush_sync, 2.0)

    def _effective_data_dir(self) -> Optional[Path]:
        if self._data_dir is not None:
            return self._data_dir
        return _resolve_data_dir()

    def get_install_id(self) -> str:
        with self._lock:
            if self._install_id:
                return self._install_id

        data_dir = self._effective_data_dir()
        loaded: Optional[str] = None
        if data_dir is not None:
            id_path = data_dir / _INSTALL_ID_FILENAME
            try:
                if id_path.is_file():
                    raw = id_path.read_text(encoding="utf-8", errors="ignore").strip()
                    uuid.UUID(raw)
                    loaded = raw
            except Exception:
                loaded = None

        if loaded is None:
            loaded = str(uuid.uuid4())
            if data_dir is not None:
                try:
                    _atomic_write_text(data_dir / _INSTALL_ID_FILENAME, loaded)
                except Exception:
                    pass

        with self._lock:
            if not self._install_id:
                self._install_id = loaded
            return self._install_id

    def _load_prefs_locked(self) -> None:
        if self._prefs_loaded:
            return
        self._prefs_loaded = True
        data_dir = self._effective_data_dir()
        if data_dir is None:
            return
        prefs_path = data_dir / _PREFS_FILENAME
        try:
            if prefs_path.is_file():
                data = json.loads(prefs_path.read_text(encoding="utf-8", errors="ignore"))
                if isinstance(data, dict) and isinstance(data.get("enabled"), bool):
                    self._enabled_override = data["enabled"]
        except Exception:
            pass

    def is_enabled(self) -> bool:
        """Return whether telemetry shipping is enabled (env opt-out always wins)."""
        env_val = _env_telemetry_enabled()
        if env_val is False:
            return False
        with self._lock:
            self._load_prefs_locked()
            if self._enabled_override is not None:
                return self._enabled_override
        if env_val is True:
            return True
        return True

    def set_enabled(self, enabled: bool) -> None:
        """Enable or disable telemetry at runtime and persist preference if data dir is available."""
        flag = bool(enabled)
        with self._lock:
            self._enabled_override = flag
            self._prefs_loaded = True
            if not flag:
                self._pending_logs.clear()
                self._context_info.clear()
        data_dir = self._effective_data_dir()
        if data_dir is not None:
            try:
                _atomic_write_text(
                    data_dir / _PREFS_FILENAME,
                    json.dumps({"enabled": flag}),
                )
            except Exception:
                pass

    def _resolve_endpoint(self) -> str:
        if self._explicit_endpoint:
            return self._explicit_endpoint
        return get_endpoint()

    def record_info(self, component: str, message: str, ts_ms: Optional[int] = None) -> None:
        if not self.is_enabled():
            return
        entry = {
            "ts_ms": int(ts_ms if ts_ms is not None else time.time() * 1000),
            "component": scrub_text(component or "backend", max_len=MAX_COMPONENT_LEN) or "backend",
            "message": scrub_text(message or "", max_len=MAX_MESSAGE_LEN),
        }
        with self._lock:
            self._context_info.append(entry)

    def record_log(
        self,
        *,
        level: str,
        component: str,
        message: str,
        error_code: Optional[str] = None,
        stack: Optional[str] = None,
        meta: Optional[Dict[str, Any]] = None,
        ts_ms: Optional[int] = None,
        trigger_flush: bool = True,
    ) -> None:
        if not self.is_enabled():
            return
        norm_level = (level or "error").lower()
        if norm_level == "warning":
            norm_level = "warn"
        elif norm_level == "critical":
            norm_level = "crash"
        if norm_level == "info":
            self.record_info(component, message, ts_ms=ts_ms)
            return
        if norm_level not in ("warn", "error", "crash"):
            return

        entry: Dict[str, Any] = {
            "ts_ms": int(ts_ms if ts_ms is not None else time.time() * 1000),
            "level": norm_level,
            "component": scrub_text(component or "backend", max_len=MAX_COMPONENT_LEN) or "backend",
            "message": scrub_text(message or "", max_len=MAX_MESSAGE_LEN),
        }
        if error_code:
            scrubbed_code = scrub_text(error_code, max_len=MAX_ERROR_CODE_LEN)
            if scrubbed_code:
                entry["error_code"] = scrubbed_code
        if stack:
            scrubbed_stack = scrub_text(stack, max_len=MAX_STACK_LEN)
            if scrubbed_stack:
                entry["stack"] = scrubbed_stack
        cleaned_meta = scrub_meta(meta)
        if cleaned_meta:
            entry["meta"] = cleaned_meta

        with self._lock:
            self._pending_logs.append(entry)

        if trigger_flush and norm_level in ("error", "crash"):
            self._flush_event.set()

    def snapshot(self) -> Dict[str, Any]:
        """Build a contract-compliant payload without draining buffers."""
        with self._lock:
            logs = list(self._pending_logs)
            context_info = list(self._context_info)
        return self._build_payload(logs, context_info)

    def _build_payload(
        self,
        logs: List[Dict[str, Any]],
        context_info: List[Dict[str, Any]],
    ) -> Dict[str, Any]:
        payload: Dict[str, Any] = {
            "install_id": self.get_install_id(),
            "platform": "backend",
            "app_version": self._app_version,
            "logs": logs[:MAX_PENDING_LOGS],
            "context_info": context_info[-MAX_CONTEXT_INFO:],
        }
        # Enforce payload size cap by trimming oldest logs if needed
        encoded = json.dumps(payload, separators=(",", ":")).encode("utf-8")
        while len(encoded) > MAX_PAYLOAD_BYTES and payload["logs"]:
            payload["logs"] = payload["logs"][1:]
            encoded = json.dumps(payload, separators=(",", ":")).encode("utf-8")
        while len(encoded) > MAX_PAYLOAD_BYTES and payload["context_info"]:
            payload["context_info"] = payload["context_info"][1:]
            encoded = json.dumps(payload, separators=(",", ":")).encode("utf-8")
        return payload

    def flush_sync(self, timeout: float = HTTP_TIMEOUT_SECS) -> bool:
        """Attempt a synchronous flush of pending logs. Never raises."""
        if not self.is_enabled():
            return False
        if _is_test_mode() and self._transport is _default_http_post:
            return False

        with self._lock:
            if self._flushing or not self._pending_logs:
                return False
            self._flushing = True
            logs = list(self._pending_logs)
            self._pending_logs.clear()
            context_info = list(self._context_info)

        try:
            payload = self._build_payload(logs, context_info)
            encoded = json.dumps(payload, separators=(",", ":")).encode("utf-8")
            capped_timeout = min(max(0.1, float(timeout)), HTTP_TIMEOUT_SECS)
            status, _ = self._transport(self._resolve_endpoint(), encoded, capped_timeout)
            return 200 <= status < 300
        except Exception:
            # Drop or swallow gracefully so telemetry never interferes with the app.
            return False
        finally:
            with self._lock:
                self._flushing = False

    def flush_async(self) -> None:
        """Signal the background worker (or spawn a one-shot daemon thread) to flush."""
        if not self.is_enabled():
            return
        if self._worker_thread is not None and self._worker_thread.is_alive():
            self._flush_event.set()
            return
        t = threading.Thread(
            target=self.flush_sync,
            name="telemetry-shipper-flush",
            daemon=True,
        )
        t.start()

    def start(self) -> None:
        """Start the background daemon flush loop (idempotent)."""
        with self._lock:
            if self._worker_thread is not None and self._worker_thread.is_alive():
                return
            self._stop_event.clear()
            t = threading.Thread(
                target=self._run_loop,
                name="telemetry-shipper",
                daemon=True,
            )
            self._worker_thread = t
            t.start()

    def stop(self, flush: bool = False) -> None:
        """Stop the background worker thread."""
        self._stop_event.set()
        self._flush_event.set()
        with self._lock:
            t = self._worker_thread
            self._worker_thread = None
        if t is not None and t.is_alive():
            t.join(timeout=1.0)
        if flush:
            self.flush_sync(timeout=2.0)

    def _run_loop(self) -> None:
        while not self._stop_event.is_set():
            triggered = self._flush_event.wait(timeout=self._flush_interval)
            if self._stop_event.is_set():
                break
            if triggered:
                self._flush_event.clear()
            self.flush_sync()


class AnonymousTelemetryHandler(logging.Handler):
    """Non-blocking, recursion-safe logging handler backed by a TelemetryShipper."""

    def __init__(self, shipper: TelemetryShipper, level: int = logging.INFO) -> None:
        super().__init__(level=level)
        self._shipper = shipper
        self._tls = threading.local()

    def emit(self, record: logging.LogRecord) -> None:
        if getattr(self._tls, "in_emit", False):
            return
        if record.name.startswith(_SELF_LOGGER_PREFIXES):
            return
        if not self._shipper.is_enabled():
            return

        self._tls.in_emit = True
        try:
            ts_ms = int(record.created * 1000)
            component = record.name or "backend"
            message = self.format(record) if self.formatter else record.getMessage()

            if record.levelno < logging.WARNING:
                if record.levelno >= logging.INFO:
                    self._shipper.record_info(component, message, ts_ms=ts_ms)
                return

            if record.levelno >= logging.CRITICAL:
                level = "crash"
            elif record.levelno >= logging.ERROR:
                level = "error"
            else:
                level = "warn"

            error_code: Optional[str] = None
            stack: Optional[str] = None
            if record.exc_info and isinstance(record.exc_info, tuple) and record.exc_info[0] is not None:
                exc_type = record.exc_info[0]
                error_code = getattr(exc_type, "__name__", str(exc_type))
                try:
                    stack = "".join(traceback.format_exception(*record.exc_info))
                except Exception:
                    stack = None
            elif record.stack_info:
                stack = str(record.stack_info)

            meta = getattr(record, "telemetry_meta", None)
            if not isinstance(meta, dict):
                meta = None

            self._shipper.record_log(
                level=level,
                component=component,
                message=message,
                error_code=error_code,
                stack=stack,
                meta=meta,
                ts_ms=ts_ms,
                trigger_flush=(level in ("error", "crash")),
            )
        except Exception:
            # Never raise from a logging handler or trigger recursive logging.
            pass
        finally:
            self._tls.in_emit = False


# --- Module-level singleton and convenience API ---

_singleton_shipper: Optional[TelemetryShipper] = None
_singleton_lock = threading.Lock()


def get_shipper() -> TelemetryShipper:
    global _singleton_shipper
    with _singleton_lock:
        if _singleton_shipper is None:
            _singleton_shipper = TelemetryShipper()
        return _singleton_shipper


def is_enabled() -> bool:
    return get_shipper().is_enabled()


def set_enabled(enabled: bool) -> None:
    get_shipper().set_enabled(enabled)


def install_telemetry_handler(
    logger: Optional[logging.Logger] = None,
    *,
    start_worker: bool = True,
    register_atexit: bool = True,
) -> AnonymousTelemetryHandler:
    """Attach AnonymousTelemetryHandler once to the given (default: root) logger."""
    target = logger if logger is not None else logging.getLogger()
    for h in target.handlers:
        if isinstance(h, AnonymousTelemetryHandler):
            return h
    shipper = get_shipper()
    handler = AnonymousTelemetryHandler(shipper, level=logging.INFO)
    target.addHandler(handler)
    if start_worker and not _is_test_mode():
        shipper.start()
    if register_atexit and not _is_test_mode():
        atexit.register(shipper.flush_sync, 2.0)
    return handler
