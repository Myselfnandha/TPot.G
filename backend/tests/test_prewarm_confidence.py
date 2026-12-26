"""Unit tests verifying confidence-tiered prewarm behavior (low/medium/high)."""

from __future__ import annotations

import asyncio
from types import SimpleNamespace
from unittest.mock import AsyncMock, MagicMock, patch

import pytest


def _fake_msg(size: int = 10 * 1024 * 1024, dc_id: int = 4):
    return SimpleNamespace(
        file=SimpleNamespace(size=size),
        media=SimpleNamespace(dc_id=dc_id),
    )


@pytest.mark.asyncio
async def test_prewarm_low_confidence_no_rpcs_or_media_bytes():
    from app.routes.proxy_streaming import prewarm_media_stream

    with patch("app.services.rust_bridge.rust_bridge.ensure_dc_authed", AsyncMock()) as mock_auth, \
         patch("app.services.stream_buffer.stream_buffer.prewarm_media", AsyncMock()) as mock_head:
        await prewarm_media_stream(MagicMock(), "-100123", 10, _fake_msg(), confidence="low")
        await asyncio.sleep(0.02)
        mock_auth.assert_not_called()
        mock_head.assert_not_called()


@pytest.mark.asyncio
async def test_prewarm_medium_confidence_auths_dc_only_zero_media_bytes():
    from app.routes.proxy_streaming import prewarm_media_stream

    fake_info = SimpleNamespace(dc_id=4)
    client = MagicMock(_tenant_user_id=None, _turbo_slot=1)
    with patch("app.routes.proxy_streaming.utils._get_file_info", return_value=fake_info), \
         patch("app.services.rust_bridge.rust_bridge.is_healthy", AsyncMock(return_value=True)), \
         patch("app.services.rust_bridge.rust_bridge.ensure_dc_authed", AsyncMock(return_value=True)) as mock_auth, \
         patch("app.services.stream_buffer.stream_buffer.prewarm_media", AsyncMock()) as mock_head, \
         patch("app.routes.proxy_streaming._SLIDING_STREAM_BUFFER.prewarm_tail", AsyncMock()) as mock_tail:
        await prewarm_media_stream(client, "-100123", 11, _fake_msg(), confidence="medium")
        await asyncio.sleep(0.05)
        mock_auth.assert_awaited_once_with(4, account_idx=0, tenant_id=None)
        mock_head.assert_not_called()
        mock_tail.assert_not_called()


@pytest.mark.asyncio
async def test_prewarm_high_confidence_schedules_auth_and_head():
    from app.routes.proxy_streaming import _ACTIVE_PREFETCH_TASKS, prewarm_media_stream

    fake_info = SimpleNamespace(dc_id=4)
    client = MagicMock(_tenant_user_id=None, _turbo_slot=1)
    _ACTIVE_PREFETCH_TASKS.clear()
    with patch("app.routes.proxy_streaming.utils._get_file_info", return_value=fake_info), \
         patch("app.services.rust_bridge.rust_bridge.is_healthy", AsyncMock(return_value=True)), \
         patch("app.services.rust_bridge.rust_bridge.ensure_dc_authed", AsyncMock(return_value=True)) as mock_auth, \
         patch("app.routes.proxy_streaming._SLIDING_STREAM_BUFFER.get_slice", return_value=None), \
         patch("app.services.stream_buffer.stream_buffer.prewarm_media", AsyncMock()) as mock_head:
        await prewarm_media_stream(client, "-100123", 12, _fake_msg(), confidence="high")
        await asyncio.sleep(0.05)
        mock_auth.assert_awaited_once_with(4, account_idx=0, tenant_id=None)
        mock_head.assert_awaited_once()


@pytest.mark.asyncio
async def test_prewarm_endpoint_accepts_critical_and_cancels_disconnected_speculative():
    from app.routes.proxy_streaming import prewarm_media_endpoint

    fake_req_disconnected = MagicMock()
    fake_req_disconnected.is_disconnected = AsyncMock(return_value=True)
    fake_req_active = MagicMock()
    fake_req_active.is_disconnected = AsyncMock(return_value=False)

    with patch("app.routes.proxy_streaming._resolve_streaming_client", AsyncMock(return_value=(MagicMock(), None, None, None))), \
         patch("app.routes.proxy_streaming.get_streamable_message", AsyncMock(return_value=_fake_msg())), \
         patch("app.task_utils.spawn_background_task") as mock_spawn:
        res_cancelled = await prewarm_media_endpoint("-100123", 13, fake_req_disconnected, confidence="medium")
        assert res_cancelled["status"] == "cancelled"
        assert res_cancelled["prewarming"] is False
        mock_spawn.assert_not_called()

        res_critical = await prewarm_media_endpoint("-100123", 13, fake_req_active, confidence="critical")
        assert res_critical["status"] == "ok"
        assert res_critical["confidence"] == "critical"
        assert res_critical["prewarming"] is True
        mock_spawn.assert_called_once()


@pytest.mark.asyncio
async def test_prewarm_endpoint_critical_runs_even_if_is_disconnected_true():
    from app.routes.proxy_streaming import prewarm_media_endpoint

    fake_req = MagicMock()
    fake_req.is_disconnected = AsyncMock(return_value=True)

    with patch("app.routes.proxy_streaming._resolve_streaming_client", AsyncMock(return_value=(MagicMock(), None, None, None))), \
         patch("app.routes.proxy_streaming.get_streamable_message", AsyncMock(return_value=_fake_msg())), \
         patch("app.task_utils.spawn_background_task") as mock_spawn:
        res = await prewarm_media_endpoint("-100123", 14, fake_req, confidence="critical")
        assert res["status"] == "ok"
        assert res["confidence"] == "critical"
        assert res["prewarming"] is True
        mock_spawn.assert_called_once()
