"""Unit tests for GitHub auto-update check and platform-aware installer."""

import hashlib
import os
import tempfile
from pathlib import Path
from unittest.mock import AsyncMock, MagicMock, patch

import pytest
from fastapi import FastAPI
from fastapi.testclient import TestClient

from app import config
from app.routes.system import router as system_router
from app.services import updater


SAMPLE_ASSETS = [
    {"name": "TPotG-1.2.0-linux-amd64.AppImage", "browser_download_url": "https://example.com/TPotG-1.2.0-linux-amd64.AppImage", "size": 100},
    {"name": "TPotG-1.2.0-linux-amd64.deb", "browser_download_url": "https://example.com/TPotG-1.2.0-linux-amd64.deb", "size": 100},
    {"name": "TPotG-1.2.0-linux-arm64.deb", "browser_download_url": "https://example.com/TPotG-1.2.0-linux-arm64.deb", "size": 100},
    {"name": "TPotG-1.2.0-linux-amd64-portable.tar.gz", "browser_download_url": "https://example.com/TPotG-1.2.0-linux-amd64-portable.tar.gz", "size": 100},
    {"name": "TPotG-1.2.0-win-amd64-setup.exe", "browser_download_url": "https://example.com/TPotG-1.2.0-win-amd64-setup.exe", "size": 100},
    {"name": "TPotG-1.2.0-win-amd64-portable.zip", "browser_download_url": "https://example.com/TPotG-1.2.0-win-amd64-portable.zip", "size": 100},
    {"name": "TPotG-1.2.0-macos-arm64.dmg", "browser_download_url": "https://example.com/TPotG-1.2.0-macos-arm64.dmg", "size": 100},
    {"name": "TPotG-1.2.0-macos-amd64.dmg", "browser_download_url": "https://example.com/TPotG-1.2.0-macos-amd64.dmg", "size": 100},
    {"name": "SHA256SUMS.txt", "browser_download_url": "https://example.com/SHA256SUMS.txt", "size": 50},
]


@pytest.fixture(autouse=True)
def _reset_updater_cache():
    updater.clear_update_cache()
    yield
    updater.clear_update_cache()


def test_config_defaults():
    assert config.GITHUB_REPO == "Myselfnandha/TPot.G"
    assert isinstance(config.APP_VERSION, str) and len(config.APP_VERSION) > 0


@pytest.mark.parametrize(
    ("latest", "current", "expected"),
    [
        ("v1.2.0", "1.1.0", True),
        ("1.10.0", "1.2.0", True),
        ("1.1.0", "1.1.0", False),
        ("v1.1.0", "1.1.0", False),
        ("1.0.9", "1.1.0", False),
        ("1.2.0-beta.1", "1.2.0", False),
        ("1.2.0", "1.2.0-beta.1", True),
        ("1.2.0-beta.2", "1.2.0-beta.1", True),
    ],
)
def test_semver_comparison(latest, current, expected):
    assert updater.is_newer_version(latest, current) is expected


def test_select_asset_linux_appimage():
    asset, sums_url = updater.select_asset(
        SAMPLE_ASSETS, "linux", "amd64", is_appimage=True, has_dpkg=True, in_docker=False
    )
    assert asset["name"] == "TPotG-1.2.0-linux-amd64.AppImage"
    assert sums_url == "https://example.com/SHA256SUMS.txt"


def test_select_asset_linux_deb_and_arm64():
    asset_amd64, _ = updater.select_asset(
        SAMPLE_ASSETS, "linux", "amd64", is_appimage=False, has_dpkg=True, in_docker=False
    )
    asset_arm64, _ = updater.select_asset(
        SAMPLE_ASSETS, "linux", "arm64", is_appimage=False, has_dpkg=True, in_docker=False
    )
    assert asset_amd64["name"] == "TPotG-1.2.0-linux-amd64.deb"
    assert asset_arm64["name"] == "TPotG-1.2.0-linux-arm64.deb"


def test_select_asset_linux_portable_fallback():
    asset, _ = updater.select_asset(
        SAMPLE_ASSETS, "linux", "amd64", is_appimage=False, has_dpkg=False, in_docker=False
    )
    assert asset["name"] == "TPotG-1.2.0-linux-amd64-portable.tar.gz"


def test_select_asset_windows():
    asset, _ = updater.select_asset(SAMPLE_ASSETS, "windows", "amd64", in_docker=False)
    assert asset["name"] == "TPotG-1.2.0-win-amd64-setup.exe"

    portable_only = [a for a in SAMPLE_ASSETS if not a["name"].endswith(".exe")]
    asset_zip, _ = updater.select_asset(portable_only, "windows", "amd64", in_docker=False)
    assert asset_zip["name"] == "TPotG-1.2.0-win-amd64-portable.zip"


def test_select_asset_macos():
    asset_arm, _ = updater.select_asset(SAMPLE_ASSETS, "darwin", "arm64", in_docker=False)
    asset_x64, _ = updater.select_asset(SAMPLE_ASSETS, "darwin", "amd64", in_docker=False)
    assert asset_arm["name"] == "TPotG-1.2.0-macos-arm64.dmg"
    assert asset_x64["name"] == "TPotG-1.2.0-macos-amd64.dmg"


def test_select_asset_docker():
    asset, sums_url = updater.select_asset(SAMPLE_ASSETS, "linux", "amd64", in_docker=True)
    assert asset is None
    assert sums_url == "https://example.com/SHA256SUMS.txt"


@pytest.mark.asyncio
async def test_check_for_update_and_ttl_cache(monkeypatch):
    monkeypatch.setattr(config, "APP_VERSION", "1.1.0")
    monkeypatch.setattr(updater, "is_docker", lambda: False)
    monkeypatch.setattr(updater, "detect_platform", lambda: "linux")
    monkeypatch.setattr(updater, "detect_arch", lambda: "amd64")

    mock_resp = MagicMock()
    mock_resp.json.return_value = {
        "tag_name": "v1.2.0",
        "name": "v1.2.0",
        "body": "Release notes",
        "html_url": "https://github.com/Myselfnandha/TPot.G/releases/tag/v1.2.0",
        "published_at": "2026-12-01T00:00:00Z",
        "assets": SAMPLE_ASSETS,
    }
    mock_resp.raise_for_status = MagicMock()

    mock_client = AsyncMock()
    mock_client.get = AsyncMock(return_value=mock_resp)
    mock_client.__aenter__ = AsyncMock(return_value=mock_client)
    mock_client.__aexit__ = AsyncMock(return_value=False)

    with patch("app.services.updater.httpx.AsyncClient", return_value=mock_client):
        res_default = await updater.check_for_update(force=False)
        assert res_default["update_available"] is False

        res1 = await updater.check_for_update(force=False, include_minor=True)
        res2 = await updater.check_for_update(force=False, include_minor=True)
        assert mock_client.get.call_count == 2
        assert res1["update_available"] is True
        assert res1["latest_version"] == "1.2.0"
        assert res2["latest_version"] == "1.2.0"

        await updater.check_for_update(force=True, include_minor=True)
        assert mock_client.get.call_count == 3


def test_release_channel_eligibility():
    assert updater.is_release_eligible("v2.0.0", "1.1.0", is_prerelease=False, include_minor=False, include_beta=False) is True
    assert updater.is_release_eligible("v1.2.0", "1.1.0", is_prerelease=False, include_minor=False, include_beta=False) is False
    assert updater.is_release_eligible("v1.2.0", "1.1.0", is_prerelease=False, include_minor=True, include_beta=False) is True
    assert updater.is_release_eligible("v2.0.0-beta.1", "1.1.0", is_prerelease=True, include_minor=False, include_beta=False) is False
    assert updater.is_release_eligible("v2.0.0-beta.1", "1.1.0", is_prerelease=True, include_minor=False, include_beta=True) is True


@pytest.mark.asyncio
async def test_install_update_docker_manual(monkeypatch):
    monkeypatch.setattr(updater, "is_docker", lambda: True)
    res = await updater.install_update()
    assert res["status"] == "docker_manual"
    assert "docker pull ghcr.io/myselfnandha/tpot.g:latest && docker compose up -d" in res["message"]


def _make_download_client(payload: bytes, sums_text: str):
    class _FakeStreamResp:
        def raise_for_status(self):
            pass

        async def aiter_bytes(self, chunk_size=65536):
            yield payload

        async def __aenter__(self):
            return self

        async def __aexit__(self, *args):
            return False

    sums_resp = MagicMock()
    sums_resp.text = sums_text
    sums_resp.raise_for_status = MagicMock()

    client = MagicMock()
    client.stream = MagicMock(return_value=_FakeStreamResp())
    client.get = AsyncMock(return_value=sums_resp)
    client.__aenter__ = AsyncMock(return_value=client)
    client.__aexit__ = AsyncMock(return_value=False)
    return client


@pytest.mark.asyncio
async def test_install_update_sha256_mismatch_fails_closed(monkeypatch, tmp_path):
    monkeypatch.setattr(updater, "is_docker", lambda: False)
    monkeypatch.setattr(tempfile, "mkdtemp", lambda prefix="": str(tmp_path))

    check_payload = {
        "current_version": "1.1.0",
        "latest_version": "1.2.0",
        "update_available": True,
        "platform": "linux",
        "arch": "amd64",
        "is_docker": False,
        "asset": {"name": "TPotG-1.2.0-linux-amd64.deb", "url": "https://example.com/app.deb", "size": 10},
        "sha256sums_url": "https://example.com/SHA256SUMS.txt",
    }
    monkeypatch.setattr(updater, "check_for_update", AsyncMock(return_value=check_payload))

    client = _make_download_client(b"corrupted-deb-bytes", "deadbeef  TPotG-1.2.0-linux-amd64.deb\n")
    with patch("app.services.updater.httpx.AsyncClient", return_value=client):
        with pytest.raises(ValueError, match="SHA256 verification failed"):
            await updater.install_update()

    assert not (tmp_path / "TPotG-1.2.0-linux-amd64.deb").exists()


@pytest.mark.asyncio
async def test_install_update_linux_deb_fallback(monkeypatch, tmp_path):
    monkeypatch.setattr(updater, "is_docker", lambda: False)
    monkeypatch.setattr(tempfile, "mkdtemp", lambda prefix="": str(tmp_path))

    payload = b"valid-deb-bytes"
    digest = hashlib.sha256(payload).hexdigest()
    sums_text = f"{digest}  TPotG-1.2.0-linux-amd64.deb\n"

    check_payload = {
        "current_version": "1.1.0",
        "latest_version": "1.2.0",
        "update_available": True,
        "platform": "linux",
        "arch": "amd64",
        "is_docker": False,
        "asset": {"name": "TPotG-1.2.0-linux-amd64.deb", "url": "https://example.com/app.deb", "size": len(payload)},
        "sha256sums_url": "https://example.com/SHA256SUMS.txt",
    }
    monkeypatch.setattr(updater, "check_for_update", AsyncMock(return_value=check_payload))

    client = _make_download_client(payload, sums_text)
    failed_proc = MagicMock(returncode=1)
    with patch("app.services.updater.httpx.AsyncClient", return_value=client), \
         patch("app.services.updater.subprocess.run", return_value=failed_proc):
        res = await updater.install_update()

    assert res["status"] == "downloaded_only"
    assert "sudo dpkg -i" in res["command"]
    assert Path(res["path"]).exists()


@pytest.mark.asyncio
async def test_install_update_linux_appimage_atomic_replace(monkeypatch, tmp_path):
    monkeypatch.setattr(updater, "is_docker", lambda: False)
    dl_dir = tmp_path / "dl"
    dl_dir.mkdir()
    monkeypatch.setattr(tempfile, "mkdtemp", lambda prefix="": str(dl_dir))

    current_appimage = tmp_path / "TPotG.AppImage"
    current_appimage.write_bytes(b"old-appimage")
    monkeypatch.setenv("APPIMAGE", str(current_appimage))

    new_bytes = b"new-appimage-binary"
    digest = hashlib.sha256(new_bytes).hexdigest()
    check_payload = {
        "current_version": "1.1.0",
        "latest_version": "1.2.0",
        "update_available": True,
        "platform": "linux",
        "arch": "amd64",
        "is_docker": False,
        "asset": {"name": "TPotG-1.2.0-linux-amd64.AppImage", "url": "https://example.com/app.AppImage", "size": len(new_bytes)},
        "sha256sums_url": "https://example.com/SHA256SUMS.txt",
    }
    monkeypatch.setattr(updater, "check_for_update", AsyncMock(return_value=check_payload))

    client = _make_download_client(new_bytes, f"{digest}  TPotG-1.2.0-linux-amd64.AppImage\n")
    with patch("app.services.updater.httpx.AsyncClient", return_value=client):
        res = await updater.install_update()

    assert res["status"] == "installed"
    assert current_appimage.read_bytes() == new_bytes
    assert os.access(current_appimage, os.X_OK)


@pytest.mark.asyncio
@pytest.mark.parametrize(
    ("plat", "asset_name", "expected_cmd_prefix"),
    [
        ("windows", "TPotG-1.2.0-win-amd64-setup.exe", "/SILENT"),
        ("darwin", "TPotG-1.2.0-macos-arm64.dmg", "open"),
    ],
)
async def test_install_update_windows_and_macos(monkeypatch, tmp_path, plat, asset_name, expected_cmd_prefix):
    monkeypatch.setattr(updater, "is_docker", lambda: False)
    monkeypatch.setattr(tempfile, "mkdtemp", lambda prefix="": str(tmp_path))

    payload = b"installer-bytes"
    digest = hashlib.sha256(payload).hexdigest()
    check_payload = {
        "current_version": "1.1.0",
        "latest_version": "1.2.0",
        "update_available": True,
        "platform": plat,
        "arch": "amd64",
        "is_docker": False,
        "asset": {"name": asset_name, "url": f"https://example.com/{asset_name}", "size": len(payload)},
        "sha256sums_url": "https://example.com/SHA256SUMS.txt",
    }
    monkeypatch.setattr(updater, "check_for_update", AsyncMock(return_value=check_payload))

    client = _make_download_client(payload, f"{digest}  {asset_name}\n")
    with patch("app.services.updater.httpx.AsyncClient", return_value=client), \
         patch("app.services.updater.subprocess.Popen") as mock_popen:
        res = await updater.install_update()

    assert res["status"] == "installing"
    args = mock_popen.call_args[0][0]
    assert expected_cmd_prefix in args


def test_system_update_routes(monkeypatch):
    app = FastAPI()
    app.include_router(system_router)

    from app.auth import verify_auth, verify_admin_auth
    app.dependency_overrides[verify_auth] = lambda: {"is_admin": True}
    app.dependency_overrides[verify_admin_auth] = lambda: {"is_admin": True}

    monkeypatch.setattr(
        updater,
        "check_for_update",
        AsyncMock(return_value={"current_version": "1.1.0", "latest_version": "1.2.0", "update_available": True}),
    )
    monkeypatch.setattr(
        updater,
        "install_update",
        AsyncMock(return_value={"status": "docker_manual", "message": "Run: docker pull ghcr.io/myselfnandha/tpot.g:latest && docker compose up -d"}),
    )

    client = TestClient(app)
    r1 = client.get("/api/system/update/check?force=true")
    assert r1.status_code == 200
    assert r1.json()["update_available"] is True

    r2 = client.post("/api/system/update/install")
    assert r2.status_code == 200
    assert r2.json()["status"] == "docker_manual"


def test_detect_install_method_non_debian_linux(monkeypatch):
    monkeypatch.setattr(updater, "_is_debian_like_linux", lambda: False)
    monkeypatch.delenv("APPIMAGE", raising=False)
    assert updater.detect_install_method("linux", in_docker=False) == "unknown"


@pytest.mark.asyncio
async def test_check_for_update_unknown_install_disables_auto_install(monkeypatch):
    monkeypatch.setattr(config, "APP_VERSION", "1.1.0")
    monkeypatch.setattr(updater, "is_docker", lambda: False)
    monkeypatch.setattr(updater, "detect_platform", lambda: "linux")
    monkeypatch.setattr(updater, "detect_arch", lambda: "amd64")
    monkeypatch.setattr(updater, "_is_debian_like_linux", lambda: False)
    monkeypatch.delenv("APPIMAGE", raising=False)

    mock_resp = MagicMock()
    mock_resp.json.return_value = {
        "tag_name": "v1.2.0",
        "name": "v1.2.0",
        "body": "**Full Changelog**: https://github.com/Myselfnandha/TPot.G/compare/v1.1.0...v1.2.0",
        "html_url": "https://github.com/Myselfnandha/TPot.G/releases/tag/v1.2.0",
        "published_at": "2026-12-01T00:00:00Z",
        "assets": SAMPLE_ASSETS,
    }
    mock_resp.raise_for_status = MagicMock()

    mock_client = AsyncMock()
    mock_client.get = AsyncMock(return_value=mock_resp)
    mock_client.__aenter__ = AsyncMock(return_value=mock_client)
    mock_client.__aexit__ = AsyncMock(return_value=False)

    with patch("app.services.updater.httpx.AsyncClient", return_value=mock_client):
        res = await updater.check_for_update(force=True)
    assert res["install_method"] == "portable"
    assert res["can_auto_install"] is True

    deb_only_assets = [a for a in SAMPLE_ASSETS if a["name"].endswith(".deb")]
    mock_resp.json.return_value["assets"] = deb_only_assets
    updater.clear_update_cache()
    with patch("app.services.updater.httpx.AsyncClient", return_value=mock_client):
        res_deb = await updater.check_for_update(force=True)
    assert res_deb["install_method"] == "unknown"
    assert res_deb["can_auto_install"] is False


@pytest.mark.asyncio
async def test_check_for_update_debian_portable_fallback_enables_auto_install(monkeypatch):
    monkeypatch.setattr(config, "APP_VERSION", "1.1.0")
    monkeypatch.setattr(updater, "is_docker", lambda: False)
    monkeypatch.setattr(updater, "detect_platform", lambda: "linux")
    monkeypatch.setattr(updater, "detect_arch", lambda: "amd64")
    monkeypatch.setattr(updater, "_is_debian_like_linux", lambda: True)
    monkeypatch.setattr(updater.shutil, "which", lambda cmd: "/usr/bin/dpkg" if cmd == "dpkg" else None)
    monkeypatch.delenv("APPIMAGE", raising=False)

    portable_assets = [a for a in SAMPLE_ASSETS if a["name"].endswith("-portable.tar.gz")]
    mock_resp = MagicMock()
    mock_resp.json.return_value = {
        "tag_name": "v1.2.0",
        "name": "v1.2.0",
        "body": "",
        "html_url": "https://github.com/Myselfnandha/TPot.G/releases/tag/v1.2.0",
        "published_at": "2026-12-01T00:00:00Z",
        "assets": portable_assets,
    }
    mock_resp.raise_for_status = MagicMock()

    mock_client = AsyncMock()
    mock_client.get = AsyncMock(return_value=mock_resp)
    mock_client.__aenter__ = AsyncMock(return_value=mock_client)
    mock_client.__aexit__ = AsyncMock(return_value=False)

    updater.clear_update_cache()
    with patch("app.services.updater.httpx.AsyncClient", return_value=mock_client):
        res = await updater.check_for_update(force=True)
    assert res["install_method"] == "portable"
    assert res["can_auto_install"] is True
    assert res["asset"]["url"].endswith("-portable.tar.gz")


def test_playback_diagnostics_summary_and_route(monkeypatch):
    from app.services.playback_diagnostics import PlaybackDiagnosticsRecorder

    rec = PlaybackDiagnosticsRecorder()
    rec.record("-100123", 42, "play_clicked", player="vlc", filename="movie.mkv")
    rec.record("-100123", 42, "first_http_request")
    rec.record("-100123", 42, "first_response_byte", source="telegram", accounts_serving=2)
    rec.record("-100123", 42, "seek_request", range_start=1048576)
    rec.record("-100123", 42, "seek_first_byte", source="cache", range_start=1048576)
    rec.record("-100123", 42, "playback_resumed", player="vlc")

    summary = rec.get_last_playback_summary()
    assert summary is not None
    assert summary["player"] == "vlc"
    assert summary["filename"] == "movie.mkv"
    assert summary["first_source"] == "telegram"
    assert summary["seek_source"] == "cache"
    assert summary["accounts_serving"] == 2
    assert summary["player_telemetry_confirmed"] is True
    assert summary["play_to_first_request_ms"] is not None
    assert summary["first_request_to_first_byte_ms"] is not None
    assert summary["seek_to_first_byte_ms"] is not None
    assert summary["first_byte_to_resumed_ms"] is not None

    app = FastAPI()
    app.include_router(system_router)
    from app.auth import verify_auth
    app.dependency_overrides[verify_auth] = lambda: {"is_admin": True}
    monkeypatch.setattr("app.services.playback_diagnostics.playback_diagnostics", rec)
    client = TestClient(app)
    resp = client.get("/api/system/playback-diagnostics")
    assert resp.status_code == 200
    body = resp.json()
    assert body["last_playback"]["filename"] == "movie.mkv"
