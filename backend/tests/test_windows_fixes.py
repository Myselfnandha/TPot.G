import sys
from types import SimpleNamespace

import pytest

from app import auth as auth_mod
from app import config as config_mod
from app.services import app_settings_store, stream_cache, updater


def _fake_request(client_host: str, host_header: str = "127.0.0.1:8088"):
    return SimpleNamespace(
        client=SimpleNamespace(host=client_host),
        headers={"host": host_header},
    )


def test_is_direct_loopback_client_unwraps_ipv4_mapped_ipv6(monkeypatch):
    monkeypatch.delenv("PYTEST_CURRENT_TEST", raising=False)
    monkeypatch.delenv("TG_TEST_MODE", raising=False)

    assert auth_mod.is_direct_loopback_client(_fake_request("::ffff:127.0.0.1")) is True
    assert auth_mod.is_direct_loopback_client(_fake_request("::FFFF:127.0.0.1")) is True
    assert auth_mod.is_direct_loopback_client(_fake_request("127.0.0.1")) is True
    assert auth_mod.is_direct_loopback_client(_fake_request("::1")) is True
    assert auth_mod.is_direct_loopback_client(_fake_request("::ffff:192.168.1.50")) is False


def test_atomic_replace_retries_on_permission_error(monkeypatch, tmp_path):
    src = tmp_path / "src.bin"
    dst = tmp_path / "dst.bin"
    src.write_bytes(b"new-data")

    calls = {"count": 0}
    real_replace = stream_cache.os.replace

    def _flaky_replace(a, b):
        calls["count"] += 1
        if calls["count"] < 3:
            raise PermissionError(32, "file in use")
        return real_replace(a, b)

    monkeypatch.setattr(stream_cache.os, "replace", _flaky_replace)
    monkeypatch.setattr(stream_cache.time, "sleep", lambda _s: None)

    stream_cache._atomic_replace(src, dst, retries=4, delay=0.01)

    assert calls["count"] == 3
    assert dst.read_bytes() == b"new-data"
    assert not src.exists()


def test_hydrate_config_from_db_loads_telegram_api_credentials(monkeypatch):
    orig_id = config_mod.API_ID
    orig_raw = config_mod.API_ID_RAW
    orig_hash = config_mod.API_HASH
    store = {
        "TG_API_ID": "7654321",
        "TG_API_HASH": "fedcba9876543210fedcba9876543210",
    }

    monkeypatch.setattr(config_mod, "API_ID", 0)
    monkeypatch.setattr(config_mod, "API_ID_RAW", "")
    monkeypatch.setattr(config_mod, "API_HASH", "")
    monkeypatch.setattr(
        app_settings_store,
        "get_setting",
        lambda key, default=None: store.get(key, default),
    )
    monkeypatch.setattr(app_settings_store, "set_setting", lambda *a, **kw: None)

    try:
        config_mod.hydrate_config_from_db()
        assert config_mod.API_ID == 7654321
        assert config_mod.API_HASH == "fedcba9876543210fedcba9876543210"
        assert config_mod.os.environ["TG_API_ID"] == "7654321"
        assert config_mod.os.environ["TG_API_HASH"] == "fedcba9876543210fedcba9876543210"
    finally:
        config_mod.reload_telegram_api_credentials(api_id=orig_id or orig_raw, api_hash=orig_hash)


def test_windows_portable_helper_uses_strict_pid_match_and_nested_dir(tmp_path):
    script = tmp_path / "update.cmd"
    extract_dir = tmp_path / "extract"
    target_dir = tmp_path / "install"

    updater._write_windows_portable_helper(
        script_path=script,
        extract_dir=extract_dir,
        target_dir=target_dir,
        relaunch_cmd=[str(target_dir / "tpot.g.exe")],
    )

    content = script.read_text(encoding="utf-8")
    assert 'tasklist /FI "PID eq %WAIT_PID%" /NH' in content
    assert r'findstr /R "\<%WAIT_PID%\>"' in content
    assert r'if exist "' + str(extract_dir) + r'\tpot.g\tpot.g.exe"' in content
    assert 'robocopy "%SRC_DIR%"' in content


def test_run_spawn_detached_self_frozen_omits_script_path(monkeypatch):
    import run as backend_run

    captured = {}

    def _fake_popen(cmd, **kwargs):
        captured["cmd"] = cmd
        captured["kwargs"] = kwargs
        return SimpleNamespace(pid=9999)

    monkeypatch.setattr(sys, "frozen", True, raising=False)
    monkeypatch.setattr(sys, "executable", r"C:\Apps\tpot.g\tpot.g.exe")
    monkeypatch.setattr(backend_run.sys, "platform", "win32")
    monkeypatch.setattr(backend_run.subprocess, "Popen", _fake_popen)

    backend_run._spawn_detached_self(["start", "--daemon", "--tray"])

    assert captured["cmd"] == [r"C:\Apps\tpot.g\tpot.g.exe", "start", "--daemon", "--tray"]
    assert all(not part.endswith(".py") for part in captured["cmd"])
    assert "start_new_session" not in captured["kwargs"]
    assert "creationflags" in captured["kwargs"]


@pytest.mark.parametrize("host,expected", [("127.0.0.1", "http://127.0.0.1:8088"), ("0.0.0.0", "http://127.0.0.1:8088")])
def test_get_dashboard_url_uses_ipv4_loopback(monkeypatch, host, expected):
    import run as backend_run

    monkeypatch.setattr(backend_run, "HOST", host)
    assert backend_run.get_dashboard_url(8088) == expected
