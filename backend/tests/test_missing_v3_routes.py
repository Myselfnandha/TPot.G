"""Isolated unit tests for v3 routes: auth_v3, devices_v3, playback_grants_v3, telegram_link_v3, turbo_v3."""

from __future__ import annotations

import datetime
import uuid
from types import SimpleNamespace
from unittest.mock import AsyncMock, MagicMock, patch

import pytest
from fastapi import FastAPI
from fastapi.testclient import TestClient

from app.auth_v3.models import DeviceInfo, Principal
from app.auth_v3.session_service import get_current_principal, require_verified_device
from app.db.repositories.telegram_repo import PrimaryAccountConflictError
from app.db.session import get_db
from app.routes import auth_v3, devices_v3, playback_grants_v3, telegram_link_v3, turbo_v3


def _make_principal(role: str = "user", verified: bool = True) -> Principal:
    return Principal(
        user_id=uuid.uuid4(),
        role=role,
        display_name="tester",
        device_id=uuid.uuid4(),
        session_id=uuid.uuid4(),
        is_device_verified=verified,
    )


def _build_app(router, principal: Principal | None = None, fake_db=None) -> FastAPI:
    app = FastAPI()
    app.include_router(router)
    if principal is not None:
        app.dependency_overrides[get_current_principal] = lambda: principal
        app.dependency_overrides[require_verified_device] = lambda: principal
    if fake_db is None:
        fake_db = AsyncMock()

    async def _db_override():
        yield fake_db

    app.dependency_overrides[get_db] = _db_override
    return app


# ---------------------------------------------------------------------------
# auth_v3
# ---------------------------------------------------------------------------


def test_auth_v3_register_login_me_logout(monkeypatch):
    monkeypatch.setenv("ALLOW_PUBLIC_REGISTRATION", "true")
    principal = _make_principal(role="user")
    client = TestClient(_build_app(auth_v3.router, principal=principal))

    fake_user = SimpleNamespace(id=principal.user_id, display_name="alice", role="user")
    fake_device = SimpleNamespace(id=principal.device_id)

    with patch.object(auth_v3.IdentityService, "register_user", new_callable=AsyncMock, return_value=(fake_user, ["rc1"])), \
         patch.object(auth_v3.DeviceService, "register_or_resolve_device", new_callable=AsyncMock, return_value=(fake_device, True, None)), \
         patch.object(auth_v3.SessionService, "create_session", new_callable=AsyncMock, return_value=("tok-reg", None)), \
         patch.object(auth_v3.SessionService, "set_session_cookie") as mock_set_cookie:
        r = client.post("/api/v3/auth/register", json={"username": "alice", "password": "Password123!"})
    assert r.status_code == 201
    assert r.json()["session_token"] == "tok-reg"
    assert r.json()["recovery_codes"] == ["rc1"]
    mock_set_cookie.assert_called_once()

    # Registration disabled returns 403
    monkeypatch.setenv("ALLOW_PUBLIC_REGISTRATION", "false")
    r_disabled = client.post("/api/v3/auth/register", json={"username": "bob", "password": "Password123!"})
    assert r_disabled.status_code == 403

    # Login success, 401, and 429
    from app.auth_v3.identity_service import AuthenticationError, RateLimitError

    with patch.object(auth_v3.IdentityService, "authenticate_password", new_callable=AsyncMock, return_value=fake_user), \
         patch.object(auth_v3.DeviceService, "register_or_resolve_device", new_callable=AsyncMock, return_value=(fake_device, True, None)), \
         patch.object(auth_v3.SessionService, "create_session", new_callable=AsyncMock, return_value=("tok-login", None)), \
         patch.object(auth_v3.SessionService, "set_session_cookie"):
        r_login = client.post("/api/v3/auth/login", json={"username": "alice", "password": "Password123!"})
    assert r_login.status_code == 200
    assert r_login.json()["session_token"] == "tok-login"

    with patch.object(auth_v3.IdentityService, "authenticate_password", new_callable=AsyncMock, side_effect=AuthenticationError("bad creds")):
        assert client.post("/api/v3/auth/login", json={"username": "alice", "password": "wrong"}).status_code == 401

    with patch.object(auth_v3.IdentityService, "authenticate_password", new_callable=AsyncMock, side_effect=RateLimitError("slow down")):
        assert client.post("/api/v3/auth/login", json={"username": "alice", "password": "wrong"}).status_code == 429

    # /me
    r_me = client.get("/api/v3/auth/me")
    assert r_me.status_code == 200
    assert r_me.json()["user_id"] == str(principal.user_id)

    # /logout
    with patch.object(auth_v3.SessionService, "revoke_session", new_callable=AsyncMock) as mock_revoke, \
         patch.object(auth_v3.SessionService, "clear_session_cookie") as mock_clear:
        r_out = client.post("/api/v3/auth/logout")
    assert r_out.status_code == 200
    mock_revoke.assert_awaited_once()
    mock_clear.assert_called_once()


def test_auth_v3_passkey_endpoints():
    principal = _make_principal()
    client = TestClient(_build_app(auth_v3.router, principal=principal))
    cred_id = uuid.uuid4()
    fake_user = SimpleNamespace(id=principal.user_id, display_name="alice", role="user")
    fake_device = SimpleNamespace(id=principal.device_id)

    with patch.object(auth_v3.IdentityService, "get_passkey_registration_options", new_callable=AsyncMock, return_value={"challenge": "abc"}):
        r = client.post("/api/v3/auth/passkey/register-options")
    assert r.status_code == 200
    assert r.json() == {"challenge": "abc"}

    with patch.object(auth_v3.IdentityService, "verify_passkey_registration", new_callable=AsyncMock, return_value=SimpleNamespace(id=cred_id)):
        r = client.post(
            "/api/v3/auth/passkey/register-verify",
            json={"user_id": str(principal.user_id), "credential": {"id": "c1"}},
        )
    assert r.status_code == 200
    assert r.json()["credential_id"] == str(cred_id)

    with patch.object(auth_v3.IdentityService, "get_passkey_login_options", new_callable=AsyncMock, return_value={"options": {}}):
        assert client.post("/api/v3/auth/passkey/login-options", json={"username": "alice"}).status_code == 200

    with patch.object(auth_v3.IdentityService, "verify_passkey_login", new_callable=AsyncMock, return_value=fake_user), \
         patch.object(auth_v3.DeviceService, "register_or_resolve_device", new_callable=AsyncMock, return_value=(fake_device, True, None)), \
         patch.object(auth_v3.SessionService, "create_session", new_callable=AsyncMock, return_value=("tok-pk", None)), \
         patch.object(auth_v3.SessionService, "set_session_cookie"):
        r = client.post(
            "/api/v3/auth/passkey/login-verify",
            json={"username": "alice", "credential": {"id": "c1"}},
        )
    assert r.status_code == 200
    assert r.json()["session_token"] == "tok-pk"


# ---------------------------------------------------------------------------
# devices_v3
# ---------------------------------------------------------------------------


def test_devices_v3_list_pending_approve_revoke():
    principal = _make_principal()
    client = TestClient(_build_app(devices_v3.router, principal=principal))
    dev_id = uuid.uuid4()
    info = DeviceInfo(
        id=str(dev_id),
        display_name="Laptop",
        device_fingerprint="fp1",
        verified=True,
        is_current=True,
        last_seen_at=None,
        created_at="2026-01-01T00:00:00Z",
    )

    with patch.object(devices_v3.DeviceService, "list_user_devices", new_callable=AsyncMock, return_value=[info]):
        r = client.get("/api/v3/devices")
    assert r.status_code == 200
    assert r.json()[0]["display_name"] == "Laptop"

    with patch.object(devices_v3.DeviceService, "get_pending_devices", new_callable=AsyncMock, return_value=[{"id": "p1"}]):
        assert client.get("/api/v3/devices/pending").status_code == 200

    with patch.object(devices_v3.DeviceService, "get_pending_devices", new_callable=AsyncMock, side_effect=PermissionError("unverified")):
        assert client.get("/api/v3/devices/pending").status_code == 403

    assert client.post("/api/v3/devices/not-a-uuid/approve", json={}).status_code == 400
    with patch.object(devices_v3.DeviceService, "approve_device", new_callable=AsyncMock, return_value=True):
        assert client.post(f"/api/v3/devices/{dev_id}/approve", json={"challenge_code": "123456"}).status_code == 200
    with patch.object(devices_v3.DeviceService, "approve_device", new_callable=AsyncMock, return_value=False):
        assert client.post(f"/api/v3/devices/{dev_id}/approve", json={}).status_code == 400
    with patch.object(devices_v3.DeviceService, "approve_device", new_callable=AsyncMock, side_effect=PermissionError("nope")):
        assert client.post(f"/api/v3/devices/{dev_id}/approve", json={}).status_code == 403

    assert client.post("/api/v3/devices/bad/revoke").status_code == 400
    with patch.object(devices_v3.DeviceService, "revoke_device", new_callable=AsyncMock, return_value=False):
        assert client.post(f"/api/v3/devices/{dev_id}/revoke").status_code == 404
    with patch.object(devices_v3.DeviceService, "revoke_device", new_callable=AsyncMock, return_value=True):
        assert client.post(f"/api/v3/devices/{dev_id}/revoke").status_code == 200


# ---------------------------------------------------------------------------
# playback_grants_v3
# ---------------------------------------------------------------------------


def test_playback_grants_v3_issue_list_revoke():
    principal = _make_principal()
    client = TestClient(_build_app(playback_grants_v3.router, principal=principal))
    grant_info = SimpleNamespace(grant_id="gid-1", expires_at=9999999.0)

    with patch.object(playback_grants_v3.playback_grant_service, "issue_grant", return_value="signed-tok"), \
         patch.object(playback_grants_v3.playback_grant_service, "verify_grant", return_value=grant_info):
        r = client.post(
            "/api/v3/media/grants",
            json={"chat_id": "-100123", "message_id": 42, "operation": "stream"},
        )
    assert r.status_code == 200
    body = r.json()
    assert body["token"] == "signed-tok"
    assert body["grant_id"] == "gid-1"
    assert "grant=signed-tok" in body["streaming_url"]
    assert "grant=signed-tok" in body["download_url"]

    # Foreign account_id is rejected with 403
    foreign_acc = str(uuid.uuid4())
    with patch("app.services.peer_identity.authorize_account_scope", new_callable=AsyncMock, return_value=(False, None, "not owner")):
        r_forbid = client.post(
            "/api/v3/media/grants",
            json={"chat_id": "-100123", "message_id": 42, "account_id": foreign_acc},
        )
    assert r_forbid.status_code == 403

    with patch.object(playback_grants_v3.playback_grant_service, "list_user_grants", return_value=[{"grant_id": "gid-1"}]):
        assert client.get("/api/v3/media/grants").json() == [{"grant_id": "gid-1"}]

    with patch.object(playback_grants_v3.playback_grant_service, "revoke_grant", return_value=False):
        assert client.delete("/api/v3/media/grants/missing").status_code == 404
    with patch.object(playback_grants_v3.playback_grant_service, "revoke_grant", return_value=True):
        assert client.delete("/api/v3/media/grants/gid-1").json() == {"status": "revoked", "grant_id": "gid-1"}

    with patch.object(playback_grants_v3.playback_grant_service, "revoke_all_user_grants", return_value=3):
        assert client.delete("/api/v3/media/grants").json() == {"status": "all_revoked", "revoked_count": 3}


# ---------------------------------------------------------------------------
# telegram_link_v3
# ---------------------------------------------------------------------------


def test_telegram_link_v3_attempts_and_accounts():
    principal = _make_principal()
    client = TestClient(_build_app(telegram_link_v3.router, principal=principal))
    attempt_id = uuid.uuid4()
    acc_id = uuid.uuid4()

    fake_attempt = MagicMock()
    fake_attempt.to_dict.return_value = {"id": str(attempt_id), "status": "qr_ready"}

    with patch.object(telegram_link_v3.TelegramLinkService, "start_link_attempt", new_callable=AsyncMock, return_value=fake_attempt):
        r = client.post("/api/v3/telegram/link-attempts", json={"role": "primary"})
    assert r.status_code == 201
    assert r.json()["status"] == "qr_ready"

    with patch.object(telegram_link_v3.TelegramLinkService, "start_link_attempt", new_callable=AsyncMock, side_effect=PrimaryAccountConflictError("exists")):
        assert client.post("/api/v3/telegram/link-attempts", json={"role": "primary"}).status_code == 409

    with patch.object(telegram_link_v3.TelegramLinkService, "start_link_attempt", new_callable=AsyncMock, side_effect=ValueError("bad role")):
        assert client.post("/api/v3/telegram/link-attempts", json={"role": "invalid"}).status_code == 400

    assert client.get("/api/v3/telegram/link-attempts/bad-uuid").status_code == 400
    with patch.object(telegram_link_v3.TelegramLinkService, "get_link_attempt", return_value=None):
        assert client.get(f"/api/v3/telegram/link-attempts/{attempt_id}").status_code == 404
    with patch.object(telegram_link_v3.TelegramLinkService, "get_link_attempt", return_value=fake_attempt):
        assert client.get(f"/api/v3/telegram/link-attempts/{attempt_id}").status_code == 200

    assert client.post("/api/v3/telegram/link-attempts/bad-uuid/2fa", json={"password": "pw"}).status_code == 400
    with patch.object(telegram_link_v3.TelegramLinkService, "submit_2fa_password", new_callable=AsyncMock, return_value=False):
        assert client.post(f"/api/v3/telegram/link-attempts/{attempt_id}/2fa", json={"password": "pw"}).status_code == 400
    with patch.object(telegram_link_v3.TelegramLinkService, "submit_2fa_password", new_callable=AsyncMock, return_value=True):
        assert client.post(f"/api/v3/telegram/link-attempts/{attempt_id}/2fa", json={"password": "pw"}).status_code == 200

    assert client.post("/api/v3/telegram/link-attempts/bad-uuid/cancel").status_code == 400
    with patch.object(telegram_link_v3.TelegramLinkService, "cancel_link_attempt", new_callable=AsyncMock, return_value=False):
        assert client.post(f"/api/v3/telegram/link-attempts/{attempt_id}/cancel").status_code == 404
    with patch.object(telegram_link_v3.TelegramLinkService, "cancel_link_attempt", new_callable=AsyncMock, return_value=True):
        assert client.post(f"/api/v3/telegram/link-attempts/{attempt_id}/cancel").status_code == 200

    fake_acc = SimpleNamespace(
        id=acc_id,
        telegram_user_id=123456,
        role="primary",
        status="active",
        username="tg_user",
        first_name="TG",
        phone_number=None,
        created_at=datetime.datetime(2026, 1, 1, tzinfo=datetime.timezone.utc),
    )
    fake_repo = MagicMock()
    fake_repo.list_user_accounts = AsyncMock(return_value=[fake_acc])
    with patch.object(telegram_link_v3, "TelegramAccountRepository", return_value=fake_repo):
        r_list = client.get("/api/v3/telegram/accounts")
    assert r_list.status_code == 200
    assert r_list.json()[0]["telegram_user_id"] == 123456

    assert client.delete("/api/v3/telegram/accounts/bad-uuid").status_code == 400
    with patch.object(telegram_link_v3.multi_tenant_manager, "revoke_telegram_account", new_callable=AsyncMock, return_value=False):
        assert client.delete(f"/api/v3/telegram/accounts/{acc_id}").status_code == 404
    with patch.object(telegram_link_v3.multi_tenant_manager, "revoke_telegram_account", new_callable=AsyncMock, return_value=True):
        assert client.delete(f"/api/v3/telegram/accounts/{acc_id}").status_code == 200

    assert client.post("/api/v3/telegram/accounts/bad-uuid/set-primary").status_code == 400
    with patch.object(telegram_link_v3.multi_tenant_manager, "set_primary_account", new_callable=AsyncMock, return_value=False):
        assert client.post(f"/api/v3/telegram/accounts/{acc_id}/set-primary").status_code == 404
    with patch.object(telegram_link_v3.multi_tenant_manager, "set_primary_account", new_callable=AsyncMock, return_value=True):
        assert client.post(f"/api/v3/telegram/accounts/{acc_id}/set-primary").status_code == 200


# ---------------------------------------------------------------------------
# turbo_v3
# ---------------------------------------------------------------------------


def test_turbo_v3_status_and_mode():
    principal = _make_principal()
    client = TestClient(_build_app(turbo_v3.router, principal=principal))

    with patch.object(turbo_v3.turbo_pool_manager, "get_pool_status", new_callable=AsyncMock, return_value={"mode": "adaptive", "workers": 2}):
        r = client.get("/api/v3/turbo/status")
    assert r.status_code == 200
    assert r.json() == {"mode": "adaptive", "workers": 2}

    assert client.post("/api/v3/turbo/mode", json={"mode": "warp_speed"}).status_code == 400

    with patch.object(turbo_v3.turbo_pool_manager, "set_user_mode", new_callable=AsyncMock, return_value="balanced") as mock_set:
        r = client.post("/api/v3/turbo/mode", json={"mode": "  BALANCED "})
    assert r.status_code == 200
    assert r.json() == {"status": "updated", "mode": "balanced"}
    mock_set.assert_awaited_once_with(principal.user_id, "balanced")
