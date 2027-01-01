"""Isolated unit tests for feature routes: download, sniffer, tgweb."""

from __future__ import annotations

import uuid
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import AsyncMock, MagicMock, patch

import httpx
from fastapi import FastAPI
from fastapi.testclient import TestClient

from app.auth import verify_admin_auth, verify_auth
from app.auth_v3.models import Principal
from app.routes import download, sniffer, tgweb
from app.services.download_manager import DownloadStatus


def _build_app(router, admin_override: bool = True, auth_override: bool = True) -> FastAPI:
    app = FastAPI()
    app.include_router(router)
    if auth_override:
        app.dependency_overrides[verify_auth] = lambda: True
    if admin_override:
        app.dependency_overrides[verify_admin_auth] = lambda: True
    return app


# ---------------------------------------------------------------------------
# download route
# ---------------------------------------------------------------------------


def test_download_list_enqueue_and_validation():
    client = TestClient(_build_app(download.router))

    with patch.object(download.download_manager, "get_all_tasks", return_value=[{"id": "d1"}]) as mock_all:
        assert client.get("/api/download").json() == [{"id": "d1"}]
        assert client.get("/api/download/active").json() == [{"id": "d1"}]
        assert client.get("/api/download/list").json() == [{"id": "d1"}]
    assert mock_all.call_count == 3

    # Invalid URL rejected
    assert client.post("/api/download/url", json={"url": "ftp://example.com/a"}).status_code == 400

    fake_task = SimpleNamespace(id="t1", filename="video.mp4")
    with patch.object(download.download_manager, "add_url_download", new_callable=AsyncMock, return_value=fake_task):
        r = client.post("/api/download/url", json={"url": "https://example.com/video.mp4"})
    assert r.status_code == 200
    assert r.json() == {"status": "queued", "task_id": "t1", "filename": "video.mp4"}

    with patch.object(download.download_manager, "add_url_download", new_callable=AsyncMock, side_effect=ValueError("blocked")):
        assert client.post("/api/download/url", json={"url": "https://example.com/x"}).status_code == 400


def test_download_task_controls_ownership_and_upload_to_telegram(tmp_path: Path):
    owner_id = uuid.uuid4()
    other_id = uuid.uuid4()
    owner_principal = Principal(user_id=owner_id, role="user", display_name="owner")
    other_principal = Principal(user_id=other_id, role="user", display_name="other")

    dl_file = tmp_path / "done.mp4"
    dl_file.write_bytes(b"video-bytes")
    task = SimpleNamespace(
        id="task_1",
        user_id=str(owner_id),
        filename="done.mp4",
        url="https://example.com/done.mp4",
        status=DownloadStatus.COMPLETED,
        file_path=dl_file,
    )

    client = TestClient(_build_app(download.router))

    # Missing task -> 404
    with patch.dict(download.download_manager.tasks, {}, clear=True):
        assert client.post("/api/download/missing/pause").status_code == 404
        assert client.post("/api/download/missing/resume").status_code == 404
        assert client.post("/api/download/missing/cancel").status_code == 404
        assert client.post("/api/download/missing/upload-to-telegram").status_code == 404

    # Non-owner gets 404
    with patch.dict(download.download_manager.tasks, {"task_1": task}, clear=True), \
         patch.object(download, "_get_verified_principal", return_value=other_principal):
        assert client.post("/api/download/task_1/pause").status_code == 404
        assert client.post("/api/download/task_1/resume").status_code == 404
        assert client.post("/api/download/task_1/cancel").status_code == 404

    # Owner succeeds
    with patch.dict(download.download_manager.tasks, {"task_1": task}, clear=True), \
         patch.object(download, "_get_verified_principal", return_value=owner_principal), \
         patch.object(download.download_manager, "pause_task") as mock_pause, \
         patch.object(download.download_manager, "resume_task") as mock_resume, \
         patch.object(download.download_manager, "cancel_task") as mock_cancel:
        assert client.post("/api/download/task_1/pause").json() == {"status": "paused", "task_id": "task_1"}
        assert client.post("/api/download/task_1/resume").json() == {"status": "resumed", "task_id": "task_1"}
        assert client.post("/api/download/task_1/cancel").json() == {"status": "cancelled", "task_id": "task_1"}
    mock_pause.assert_called_once_with("task_1")
    mock_resume.assert_called_once_with("task_1")
    mock_cancel.assert_called_once_with("task_1")

    # Upload incomplete task -> 400
    incomplete = SimpleNamespace(
        id="task_inc",
        user_id=str(owner_id),
        filename="part.mp4",
        url="https://example.com/part.mp4",
        status=DownloadStatus.DOWNLOADING,
        file_path=dl_file,
    )
    with patch.dict(download.download_manager.tasks, {"task_inc": incomplete}, clear=True), \
         patch.object(download, "_get_verified_principal", return_value=owner_principal):
        assert client.post("/api/download/task_inc/upload-to-telegram").status_code == 400

    # Upload completed task queues UploadItem
    with patch.dict(download.download_manager.tasks, {"task_1": task}, clear=True), \
         patch.object(download, "_get_verified_principal", return_value=owner_principal), \
         patch.object(download.queue_manager, "add_task", new_callable=AsyncMock) as mock_enqueue:
        r = client.post(
            "/api/download/task_1/upload-to-telegram",
            data={"chat_id": "-100123456", "chat_name": "My Chat"},
        )
    assert r.status_code == 200
    assert r.json()["status"] == "queued_for_telegram"
    assert r.json()["chat_id"] == "-100123456"
    mock_enqueue.assert_awaited_once()


# ---------------------------------------------------------------------------
# sniffer route
# ---------------------------------------------------------------------------


def test_sniffer_status_channels_and_feed():
    client = TestClient(_build_app(sniffer.router))

    with patch.object(sniffer.sniffer_service, "get_status", return_value={"running": True}):
        assert client.get("/api/sniffer/status").json() == {"running": True}

    assert client.post("/api/sniffer/channels/add", json={"channel": "   "}).status_code == 400

    with patch.object(sniffer.sniffer_service, "add_channel", return_value=True) as mock_add, \
         patch.object(sniffer.sniffer_service, "remove_channel", return_value=True) as mock_rm, \
         patch.object(sniffer.sniffer_service, "active_channels", ["-1001"]):
        r_add = client.post("/api/sniffer/channels/add", json={"channel": " @mychan "})
        r_rm = client.post("/api/sniffer/channels/remove", json={"channel": "@mychan"})
    assert r_add.json()["success"] is True
    assert r_rm.json()["success"] is True
    mock_add.assert_called_once_with("@mychan")
    mock_rm.assert_called_once_with("@mychan")

    with patch.object(sniffer.sniffer_service, "recent_feed", [{"id": 1}]):
        assert client.get("/api/sniffer/feed").json() == [{"id": 1}]

    with patch.object(sniffer.sniffer_service, "aclear_feed", new_callable=AsyncMock) as mock_clear:
        assert client.post("/api/sniffer/feed/clear").json() == {"success": True, "count": 0}
        assert client.delete("/api/sniffer/feed").json() == {"success": True, "count": 0}
    assert mock_clear.await_count == 2


def test_sniffer_process_chat_and_scan():
    client = TestClient(_build_app(sniffer.router))

    fake_msg = SimpleNamespace(
        id=7,
        media=True,
        grouped_id=None,
        file=SimpleNamespace(name="Show.S01E01.1080p.mkv"),
    )
    fake_client = AsyncMock()
    fake_client.get_entity.return_value = SimpleNamespace(id=123)
    fake_client.get_messages.return_value = [fake_msg]

    with patch("app.telegram_client.TelegramClientManager.get_client", new_callable=AsyncMock, return_value=fake_client), \
         patch("app.routes.sniffer.utils.get_peer_id", return_value=-100123), \
         patch.object(sniffer.sniffer_service, "_process_incoming_media", new_callable=AsyncMock), \
         patch.object(sniffer.sniffer_service, "_flush_quality_group", new_callable=AsyncMock):
        r = client.post("/api/sniffer/process_chat", json={"channel": "-100123", "limit": 5})
    assert r.status_code == 200
    assert r.json() == {"success": True, "processed": 1}

    # /scan returns 503 when unauthorized
    with patch("app.telegram_client.TelegramClientManager.is_authorized", new_callable=AsyncMock, return_value=False):
        assert client.post("/api/sniffer/scan", json={}).status_code == 503

    # /scan with no targets returns empty summary
    with patch("app.telegram_client.TelegramClientManager.is_authorized", new_callable=AsyncMock, return_value=True), \
         patch("app.telegram_client.TelegramClientManager.get_client", new_callable=AsyncMock, return_value=fake_client), \
         patch.object(sniffer.sniffer_service, "active_channels", []):
        assert client.post("/api/sniffer/scan", json={}).json() == {
            "success": True,
            "scanned_channels": 0,
            "processed": 0,
            "errors": [],
        }

    # /scan handles per-channel errors gracefully
    with patch("app.telegram_client.TelegramClientManager.is_authorized", new_callable=AsyncMock, return_value=True), \
         patch("app.telegram_client.TelegramClientManager.get_client", new_callable=AsyncMock, return_value=fake_client), \
         patch.object(sniffer, "_scan_single_chat", new_callable=AsyncMock, side_effect=[2, RuntimeError("boom")]), \
         patch.object(sniffer.sniffer_service, "active_channels", ["-1001", "-1002"]):
        r_scan = client.post("/api/sniffer/scan", json={"limit": 10})
    assert r_scan.status_code == 200
    assert r_scan.json()["scanned_channels"] == 1
    assert r_scan.json()["processed"] == 2
    assert len(r_scan.json()["errors"]) == 1


# ---------------------------------------------------------------------------
# tgweb route
# ---------------------------------------------------------------------------


def test_tgweb_redirects():
    client = TestClient(_build_app(tgweb.router))
    assert client.get("/api/tgweb", follow_redirects=False).headers["location"] == "/api/tgweb/k/"
    assert client.get("/api/tgweb/k", follow_redirects=False).headers["location"] == "/api/tgweb/k/"
    assert client.get("/api/tgweb/a", follow_redirects=False).headers["location"] == "/api/tgweb/a/"


def test_tgweb_proxy_html_asset_cors_and_error():
    client = TestClient(_build_app(tgweb.router))

    html_res = MagicMock()
    html_res.status_code = 200
    html_res.headers = {
        "content-type": "text/html; charset=utf-8",
        "x-frame-options": "DENY",
        "content-security-policy": "default-src 'self'",
        "x-custom": "keep-me",
    }
    html_res.text = "<html><head><title>TG Web</title></head><body>ok</body></html>"

    mock_http = AsyncMock()
    mock_http.request.return_value = html_res

    with patch.object(tgweb, "get_http_client", return_value=mock_http):
        r = client.get(
            "/api/tgweb/k/index.html?v=1",
            headers={"Origin": "http://localhost:5173"},
        )
    assert r.status_code == 200
    assert '<base href="/api/tgweb/k/">' in r.text
    assert "x-frame-options" not in {k.lower() for k in r.headers.keys()}
    assert "content-security-policy" not in {k.lower() for k in r.headers.keys()}
    assert r.headers.get("x-custom") == "keep-me"
    assert r.headers.get("access-control-allow-origin") == "http://localhost:5173"
    assert mock_http.request.call_args.kwargs["url"] == "https://web.telegram.org/k/index.html?v=1"

    # Non-HTML asset + unknown flavor normalizes to /k/
    bin_res = MagicMock()
    bin_res.status_code = 200
    bin_res.headers = {"content-type": "application/javascript"}
    bin_res.content = b"console.log(1);"
    mock_http.request.return_value = bin_res

    with patch.object(tgweb, "get_http_client", return_value=mock_http):
        r_js = client.get("/api/tgweb/other/app.js")
    assert r_js.status_code == 200
    assert r_js.content == b"console.log(1);"
    assert mock_http.request.call_args.kwargs["url"] == "https://web.telegram.org/k/other/app.js"

    # Upstream error -> 502 HTML page
    mock_http.request.side_effect = httpx.ConnectError("upstream down")
    with patch.object(tgweb, "get_http_client", return_value=mock_http):
        r_err = client.get("/api/tgweb/a/")
    assert r_err.status_code == 502
    assert "ConnectError" in r_err.text
