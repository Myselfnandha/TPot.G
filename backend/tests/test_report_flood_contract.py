import asyncio
import json
from unittest.mock import AsyncMock, MagicMock

import httpx

from app.services.rust_bridge import RustBridge


def _make_bridge_with_capture():
    captured = {}

    class _FakeResponse:
        def __init__(self, status_code: int = 200, text: str = ""):
            self.status_code = status_code
            self.text = text

    async def _fake_post(url, json=None, timeout=None):
        captured["url"] = url
        captured["json"] = json
        captured["timeout"] = timeout
        return _FakeResponse(status_code=200)

    bridge = RustBridge(base_url="http://127.0.0.1:8099")
    fake_client = MagicMock()
    fake_client.post = AsyncMock(side_effect=_fake_post)
    bridge._get_client = MagicMock(return_value=fake_client)
    return bridge, captured


def test_report_flood_coerces_float_to_int_for_rust_u64():
    bridge, captured = _make_bridge_with_capture()

    ok = asyncio.run(bridge.report_flood(0, 708.0, tenant_id="tenant-1"))

    assert ok is True
    assert captured["url"] == "/api/safety/report_flood"
    payload = captured["json"]
    assert payload == {"account_idx": 0, "seconds": 708, "tenant_id": "tenant-1"}
    assert type(payload["account_idx"]) is int
    assert type(payload["seconds"]) is int
    # Ensure serialized JSON has integer token `708`, not `708.0` (which serde rejects for u64 with 422)
    assert '"seconds":708' in json.dumps(payload, separators=(",", ":"))


def test_report_flood_ceils_fractional_and_clamps_negative():
    bridge, captured = _make_bridge_with_capture()

    assert asyncio.run(bridge.report_flood(1, 12.2)) is True
    assert captured["json"] == {"account_idx": 1, "seconds": 13}
    assert type(captured["json"]["seconds"]) is int

    assert asyncio.run(bridge.report_flood(1, -5.0, tenant_id="default")) is True
    assert captured["json"] == {"account_idx": 1, "seconds": 0}
    assert type(captured["json"]["seconds"]) is int


def test_report_flood_rejects_non_finite_seconds():
    bridge, captured = _make_bridge_with_capture()

    assert asyncio.run(bridge.report_flood(0, float("nan"))) is False
    assert asyncio.run(bridge.report_flood(0, float("inf"))) is False
    assert captured == {}


def test_report_flood_returns_false_on_422():
    bridge = RustBridge(base_url="http://127.0.0.1:8099")
    fake_client = MagicMock()
    fake_client.post = AsyncMock(
        return_value=httpx.Response(422, text="Failed to deserialize the JSON body")
    )
    bridge._get_client = MagicMock(return_value=fake_client)

    assert asyncio.run(bridge.report_flood(0, 708)) is False
