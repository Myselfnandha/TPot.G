import asyncio
import logging
from unittest.mock import AsyncMock, MagicMock, patch

import pytest

from app.telegram_client import (
    SESSION_REVOKED_ERRORS,
    TelegramClientManager,
    _format_exc,
)


def test_format_exc_includes_type_for_empty_timeout_error():
    assert _format_exc(asyncio.TimeoutError()) == "TimeoutError"
    assert _format_exc(ConnectionError("reset by peer")) == "ConnectionError: reset by peer"


@pytest.mark.asyncio
async def test_reconnect_primary_returns_false_when_connected_but_unauthorized():
    fake_client = MagicMock()
    fake_client.is_connected.return_value = True
    fake_client.is_user_authorized = AsyncMock(return_value=False)

    with patch.object(
        TelegramClientManager,
        "get_client",
        new=AsyncMock(return_value=fake_client),
    ) as mock_get:
        result = await TelegramClientManager.reconnect_primary(timeout=2.0)

    assert result is False
    assert TelegramClientManager._is_ready is False
    assert mock_get.await_count == 1
    assert fake_client.is_user_authorized.await_count == 1


@pytest.mark.asyncio
async def test_reconnect_primary_returns_false_on_session_revoked_error():
    revoked_cls = SESSION_REVOKED_ERRORS[0]
    try:
        revoked_err = revoked_cls(request=None)
    except TypeError:
        revoked_err = revoked_cls("revoked")

    fake_client = MagicMock()
    fake_client.is_connected.return_value = True
    fake_client.is_user_authorized = AsyncMock(side_effect=revoked_err)

    with patch.object(
        TelegramClientManager,
        "get_client",
        new=AsyncMock(return_value=fake_client),
    ) as mock_get:
        result = await TelegramClientManager.reconnect_primary(timeout=2.0)

    assert result is False
    assert TelegramClientManager._is_ready is False
    assert mock_get.await_count == 1


@pytest.mark.asyncio
async def test_reconnect_primary_returns_true_when_connected_and_authorized():
    fake_client = MagicMock()
    fake_client.is_connected.return_value = True
    fake_client.is_user_authorized = AsyncMock(return_value=True)

    with patch.object(
        TelegramClientManager,
        "get_client",
        new=AsyncMock(return_value=fake_client),
    ) as mock_get:
        result = await TelegramClientManager.reconnect_primary(timeout=2.0)

    assert result is True
    assert TelegramClientManager._is_ready is True
    assert mock_get.await_count == 1


@pytest.mark.asyncio
async def test_reconnect_primary_retries_on_transient_auth_check_error():
    fake_client = MagicMock()
    fake_client.is_connected.return_value = True
    fake_client.is_user_authorized = AsyncMock(
        side_effect=[asyncio.TimeoutError(), True]
    )

    with patch.object(
        TelegramClientManager,
        "get_client",
        new=AsyncMock(return_value=fake_client),
    ) as mock_get:
        result = await TelegramClientManager.reconnect_primary(timeout=3.0)

    assert result is True
    assert TelegramClientManager._is_ready is True
    assert mock_get.await_count == 2


@pytest.mark.asyncio
async def test_reconnect_primary_times_out_when_is_user_authorized_stalls(caplog):
    fake_client = MagicMock()
    fake_client.is_connected.return_value = True

    async def _stalled_auth():
        await asyncio.Event().wait()

    fake_client.is_user_authorized = AsyncMock(side_effect=_stalled_auth)

    loop = asyncio.get_running_loop()
    start = loop.time()
    with patch.object(
        TelegramClientManager,
        "get_client",
        new=AsyncMock(return_value=fake_client),
    ), caplog.at_level(logging.DEBUG, logger="telegram_client"):
        result = await asyncio.wait_for(
            TelegramClientManager.reconnect_primary(timeout=0.6),
            timeout=3.0,
        )
    elapsed = loop.time() - start

    assert result is False
    assert TelegramClientManager._is_ready is False
    assert elapsed < 2.5
    assert fake_client.is_user_authorized.await_count >= 1
    assert "reconnect_primary auth check timed out: TimeoutError" in caplog.text


@pytest.mark.asyncio
async def test_secondary_connect_timeout_logs_exception_type(caplog):
    fake_sec = MagicMock()
    fake_sec.is_connected.return_value = False
    fake_sec.disconnect = AsyncMock()
    fake_sec.loop = asyncio.get_running_loop()

    TelegramClientManager._secondary_client = fake_sec
    TelegramClientManager._secondary_connect_backoff_until = 0.0

    with patch.object(
        TelegramClientManager,
        "_bounded_connect",
        new=AsyncMock(side_effect=asyncio.TimeoutError()),
    ), patch.object(
        TelegramClientManager,
        "_close_client_safely",
        new=AsyncMock(),
    ), patch.dict(
        "os.environ", {"TG_SESSION_STRING_2": "fake-session"}, clear=False
    ), caplog.at_level(logging.WARNING, logger="telegram_client"):
        result = await TelegramClientManager.get_secondary_client()

    assert result is None
    assert "Secondary MTProto connect error: TimeoutError" in caplog.text
