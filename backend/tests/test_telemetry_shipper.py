"""Unit tests for backend anonymous telemetry shipper."""

from __future__ import annotations

import json
import logging
from pathlib import Path
import threading
import uuid

import pytest

from app.services.telemetry_shipper import (
    AnonymousTelemetryHandler,
    DEFAULT_ENDPOINT,
    MAX_CONTEXT_INFO,
    MAX_PAYLOAD_BYTES,
    MAX_PENDING_LOGS,
    TelemetryShipper,
    get_endpoint,
    read_app_version,
    scrub_meta,
    scrub_text,
)


def _make_shipper(tmp_path: Path, captured: list[tuple[str, dict, float]] | None = None, **kwargs) -> TelemetryShipper:
    def _transport(url: str, body: bytes, timeout: float) -> tuple[int, str]:
        if captured is not None:
            captured.append((url, json.loads(body.decode("utf-8")), timeout))
        return 202, '{"ok":true}'

    return TelemetryShipper(
        data_dir=tmp_path,
        app_version="17.0.0-test",
        transport=_transport,
        **kwargs,
    )


class TestScrubber:
    def test_redacts_bot_token(self) -> None:
        raw = "Failed calling bot 123456789:AAHdqTcvCH1vGWJxfSeofSAs0K5PALDsaw"
        out = scrub_text(raw)
        assert "123456789:AAH" not in out
        assert "AAHdqTcvCH1vGWJxfSeofSAs0K5PALDsaw" not in out
        assert "[REDACTED_BOT_TOKEN]" in out

    def test_redacts_api_hash_and_session_secrets(self) -> None:
        raw = "api_hash=0123456789abcdef0123456789abcdef session_string=1BQANOTEuMTA4LjU2 secret=my_super_secret"
        out = scrub_text(raw)
        assert "0123456789abcdef0123456789abcdef" not in out
        assert "1BQANOTEuMTA4LjU2" not in out
        assert "my_super_secret" not in out

    def test_redacts_bearer_and_jwt(self) -> None:
        jwt = ".".join(
            [
                "eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9",
                "eyJzdWIiOiIxMjM0NTY3ODkwIn0",
                "dozjgNryP4J3jVmNHl0w5N_XgL0n3I9PlFUP0THsR8U",
            ]
        )
        raw = f"Authorization: Bearer {jwt}"
        out = scrub_text(raw)
        assert jwt not in out
        assert "eyJhbGci" not in out
        assert "[REDACTED]" in out

    def test_redacts_phone_and_email(self) -> None:
        raw = "User alice.smith@example.com phone=+1 (555) 234-5678 failed login"
        out = scrub_text(raw)
        assert "alice.smith@example.com" not in out
        assert "234-5678" not in out
        assert "[REDACTED_EMAIL]" in out
        assert "[REDACTED_PHONE]" in out

    def test_redacts_chat_and_user_ids(self) -> None:
        raw = "Error forwarding chat_id=-1001234567890 user_id=987654321"
        out = scrub_text(raw)
        assert "-1001234567890" not in out
        assert "987654321" not in out
        assert "[REDACTED_ID]" in out

    def test_redacts_absolute_paths_unix_and_windows(self) -> None:
        raw = r"Cannot open /home/nandha/Movies/SecretMovie.mkv or /Users/bob/file.mp4 or C:\Users\alice\Downloads\video.mp4"
        out = scrub_text(raw)
        assert "nandha" not in out
        assert "SecretMovie.mkv" not in out
        assert "/Users/bob" not in out
        assert "alice" not in out
        assert "[REDACTED_PATH]" in out

    def test_redacts_stream_urls_and_query_tokens(self) -> None:
        raw = "Stream failed https://example.com/api/proxy/stream/123?token=abc123&grant=xyz789"
        out = scrub_text(raw)
        assert "abc123" not in out
        assert "xyz789" not in out
        assert "[REDACTED_URL]" in out

    def test_scrub_meta_drops_blocked_keys_and_scrubs_values(self) -> None:
        meta = {
            "filename": "private.movie.2026.mkv",
            "file_path": "/home/nandha/private.movie.2026.mkv",
            "chat_id": -1001234567890,
            "user_id": 123456789,
            "api_hash": "0123456789abcdef0123456789abcdef",
            "stage": "buffer_fill",
            "retry_count": 3,
            "note": "contact bob@example.com",
            "nested": {"stream_url": "https://x.io/stream?token=secret", "codec": "h264"},
        }
        cleaned = scrub_meta(meta)
        assert cleaned is not None
        assert "filename" not in cleaned
        assert "file_path" not in cleaned
        assert "chat_id" not in cleaned
        assert "user_id" not in cleaned
        assert "api_hash" not in cleaned
        assert cleaned["stage"] == "buffer_fill"
        assert cleaned["retry_count"] == 3
        assert "bob@example.com" not in cleaned["note"]
        assert "stream_url" not in cleaned["nested"]
        assert cleaned["nested"]["codec"] == "h264"


class TestRingBuffersAndPayloadSchema:
    def test_ring_buffer_caps(self, tmp_path: Path) -> None:
        shipper = _make_shipper(tmp_path)
        for i in range(MAX_CONTEXT_INFO + 15):
            shipper.record_info("worker", f"info-{i}", ts_ms=1000 + i)
        for i in range(MAX_PENDING_LOGS + 20):
            shipper.record_log(level="warn", component="worker", message=f"warn-{i}", ts_ms=2000 + i, trigger_flush=False)

        payload = shipper.snapshot()
        assert len(payload["context_info"]) == MAX_CONTEXT_INFO
        assert payload["context_info"][0]["message"] == "info-15"
        assert payload["context_info"][-1]["message"] == f"info-{MAX_CONTEXT_INFO + 14}"

        assert len(payload["logs"]) == MAX_PENDING_LOGS
        assert payload["logs"][0]["message"] == "warn-20"
        assert payload["logs"][-1]["message"] == f"warn-{MAX_PENDING_LOGS + 19}"

    def test_payload_matches_worker_schema_and_sends_with_timeout(self, tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> None:
        monkeypatch.delenv("TG_TELEMETRY_ENABLED", raising=False)
        monkeypatch.delenv("TG_TELEMETRY_ENDPOINT", raising=False)
        captured: list[tuple[str, dict, float]] = []
        shipper = _make_shipper(tmp_path, captured=captured)

        shipper.record_info("stream_engine", "starting buffer for alice@example.com", ts_ms=100)
        shipper.record_log(
            level="error",
            component="stream_engine",
            message="failed reading /home/nandha/video.mkv",
            error_code="RuntimeError",
            stack="Traceback /home/nandha/app.py:42",
            meta={"filename": "video.mkv", "retry": 2},
            ts_ms=200,
            trigger_flush=False,
        )
        ok = shipper.flush_sync(timeout=10.0)
        assert ok is True
        assert len(captured) == 1

        url, body, timeout = captured[0]
        assert url == DEFAULT_ENDPOINT
        assert timeout <= 4.0

        uuid.UUID(body["install_id"])
        assert body["platform"] == "backend"
        assert body["app_version"] == "17.0.0-test"

        assert len(body["context_info"]) == 1
        assert set(body["context_info"][0].keys()) == {"ts_ms", "component", "message"}
        assert "alice@example.com" not in body["context_info"][0]["message"]

        assert len(body["logs"]) == 1
        entry = body["logs"][0]
        assert entry["ts_ms"] == 200
        assert entry["level"] == "error"
        assert entry["component"] == "stream_engine"
        assert entry["error_code"] == "RuntimeError"
        assert "nandha" not in entry["message"]
        assert "nandha" not in entry["stack"]
        assert entry["meta"] == {"retry": 2}

        assert len(json.dumps(body).encode("utf-8")) <= MAX_PAYLOAD_BYTES

    def test_install_id_persists_separately_and_reuses_value(self, tmp_path: Path) -> None:
        s1 = _make_shipper(tmp_path)
        id1 = s1.get_install_id()
        uuid.UUID(id1)
        assert (tmp_path / "telemetry_install_id").is_file()

        s2 = _make_shipper(tmp_path)
        assert s2.get_install_id() == id1


class TestOptOutAndConfig:
    @pytest.mark.parametrize("val", ["0", "false", "FALSE", "off", "Off"])
    def test_env_opt_out_disables_shipping(self, tmp_path: Path, monkeypatch: pytest.MonkeyPatch, val: str) -> None:
        monkeypatch.setenv("TG_TELEMETRY_ENABLED", val)
        captured: list[tuple[str, dict, float]] = []
        shipper = _make_shipper(tmp_path, captured=captured)
        assert shipper.is_enabled() is False
        shipper.record_log(level="error", component="x", message="boom", trigger_flush=False)
        assert shipper.flush_sync() is False
        assert captured == []

    def test_runtime_set_enabled_persists(self, tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> None:
        monkeypatch.delenv("TG_TELEMETRY_ENABLED", raising=False)
        s1 = _make_shipper(tmp_path)
        assert s1.is_enabled() is True
        s1.record_log(level="error", component="x", message="pending", trigger_flush=False)
        s1.set_enabled(False)
        assert s1.is_enabled() is False
        assert s1.snapshot()["logs"] == []

        s2 = _make_shipper(tmp_path)
        assert s2.is_enabled() is False
        s2.set_enabled(True)
        assert s2.is_enabled() is True

    def test_endpoint_override_and_version_read(self, monkeypatch: pytest.MonkeyPatch) -> None:
        monkeypatch.setenv("TG_TELEMETRY_ENDPOINT", "https://custom.example/v1/logs")
        assert get_endpoint() == "https://custom.example/v1/logs"
        ver = read_app_version()
        assert isinstance(ver, str) and len(ver) > 0

    def test_transport_failure_swallowed(self, tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> None:
        monkeypatch.delenv("TG_TELEMETRY_ENABLED", raising=False)

        def _boom(_url: str, _body: bytes, _timeout: float) -> tuple[int, str]:
            raise ConnectionError("network unreachable")

        shipper = TelemetryShipper(data_dir=tmp_path, app_version="1.0", transport=_boom)
        shipper.record_log(level="error", component="net", message="oops", trigger_flush=False)
        assert shipper.flush_sync() is False


class TestAnonymousTelemetryHandler:
    def test_captures_exception_class_and_scrubbed_traceback(self, tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> None:
        monkeypatch.delenv("TG_TELEMETRY_ENABLED", raising=False)
        shipper = _make_shipper(tmp_path)
        handler = AnonymousTelemetryHandler(shipper, level=logging.INFO)
        test_logger = logging.getLogger("test.telemetry.capture")
        test_logger.setLevel(logging.INFO)
        test_logger.propagate = False
        test_logger.addHandler(handler)
        try:
            test_logger.info("opening stream for user_id=4242424242")
            try:
                raise ValueError("bad token=secret12345 in /home/nandha/foo.mp4")
            except ValueError:
                test_logger.exception("handler boom")
            test_logger.critical("fatal crash")
        finally:
            test_logger.removeHandler(handler)

        snap = shipper.snapshot()
        assert len(snap["context_info"]) == 1
        assert "4242424242" not in snap["context_info"][0]["message"]
        assert len(snap["logs"]) == 2
        err_entry = snap["logs"][0]
        assert err_entry["level"] == "error"
        assert err_entry["error_code"] == "ValueError"
        assert "secret12345" not in err_entry["stack"]
        assert "nandha" not in err_entry["stack"]
        assert snap["logs"][1]["level"] == "crash"

    def test_recursion_safety_and_self_logger_ignored(self, tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> None:
        monkeypatch.delenv("TG_TELEMETRY_ENABLED", raising=False)
        shipper = _make_shipper(tmp_path)
        handler = AnonymousTelemetryHandler(shipper, level=logging.INFO)

        # Self logger must be skipped
        self_logger = logging.getLogger("app.services.telemetry_shipper")
        self_logger.setLevel(logging.ERROR)
        self_logger.propagate = False
        self_logger.addHandler(handler)
        try:
            self_logger.error("internal shipper error")
        finally:
            self_logger.removeHandler(handler)
        assert shipper.snapshot()["logs"] == []

        # Re-entrant emit on the same thread must not recurse or hang
        reentrant_logger = logging.getLogger("test.telemetry.reentrant")
        reentrant_logger.setLevel(logging.ERROR)
        reentrant_logger.propagate = False

        class _ReentrantFormatter(logging.Formatter):
            def format(self, record: logging.LogRecord) -> str:
                reentrant_logger.error("nested inside format")
                return super().format(record)

        handler.setFormatter(_ReentrantFormatter("%(message)s"))
        reentrant_logger.addHandler(handler)
        try:
            reentrant_logger.error("outer error")
        finally:
            reentrant_logger.removeHandler(handler)
        assert len(shipper.snapshot()["logs"]) == 1
        assert shipper.snapshot()["logs"][0]["message"] == "outer error"

    def test_thread_safety_under_concurrent_logging(self, tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> None:
        monkeypatch.delenv("TG_TELEMETRY_ENABLED", raising=False)
        shipper = _make_shipper(tmp_path)
        errors: list[Exception] = []

        def _worker(tid: int) -> None:
            try:
                for i in range(40):
                    shipper.record_info(f"t{tid}", f"info {i}")
                    shipper.record_log(level="warn", component=f"t{tid}", message=f"warn {i}", trigger_flush=False)
            except Exception as e:
                errors.append(e)

        threads = [threading.Thread(target=_worker, args=(i,)) for i in range(5)]
        for t in threads:
            t.start()
        for t in threads:
            t.join()

        assert errors == []
        snap = shipper.snapshot()
        assert len(snap["context_info"]) == MAX_CONTEXT_INFO
        assert len(snap["logs"]) == MAX_PENDING_LOGS
