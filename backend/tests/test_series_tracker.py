"""
Comprehensive unit & API tests for SeriesTrackerService and `/api/series-tracker` routes.
"""

from __future__ import annotations

import asyncio
import datetime
import os
import sys
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import AsyncMock, MagicMock, patch

import pytest
from fastapi.testclient import TestClient

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))
os.environ["TG_TEST_MODE"] = "1"

from telethon.tl.types import DocumentAttributeFilename, DocumentAttributeVideo

from app.main import app
from app.services.series_tracker import (
    SeriesTrackerService,
    clean_show_title,
    compute_quality_rank,
    parse_episode_release,
)


def _make_video_msg(
    msg_id: int,
    filename: str,
    size: int = 450 * 1024 * 1024,
    width: int = 0,
    height: int = 0,
    date_offset_sec: int = 0,
    duration: int = 1800,
    caption: str = "",
    chat_id: int = 0,
    chat: Any = None,
):
    attrs = [DocumentAttributeFilename(file_name=filename)]
    if width or height or duration:
        attrs.append(DocumentAttributeVideo(duration=duration, w=width, h=height))
    doc = SimpleNamespace(attributes=attrs)
    file_obj = SimpleNamespace(name=filename, size=size, mime_type="video/x-matroska")
    msg_date = datetime.datetime.now(datetime.timezone.utc) + datetime.timedelta(seconds=date_offset_sec)
    return SimpleNamespace(
        id=msg_id,
        media=SimpleNamespace(document=doc),
        document=doc,
        file=file_obj,
        date=msg_date,
        raw_text=caption,
        message=caption,
        chat_id=chat_id,
        chat=chat,
    )


def _make_fake_client(my_id: int = 99999, dialogs_data=None, messages_by_chat=None):
    client = MagicMock()
    client.get_me = AsyncMock(return_value=SimpleNamespace(id=my_id, first_name="Tester", username="tester"))
    client.is_user_authorized = AsyncMock(return_value=True)
    client.add_event_handler = MagicMock()
    client.remove_event_handler = MagicMock()

    fwd_counter = {"next": 7000}

    async def _forward(dest, msg_id, from_peer):
        fwd_counter["next"] += 1
        return [SimpleNamespace(id=fwd_counter["next"])]

    client.forward_messages = AsyncMock(side_effect=_forward)
    dialogs = dialogs_data or []
    client.get_dialogs = AsyncMock(return_value=dialogs)

    msgs_map = messages_by_chat or {}

    async def _get_messages(entity, limit=25):
        eid = getattr(entity, "id", entity)
        return list(msgs_map.get(eid, []))[:limit]

    async def _resolve_lookup(k):
        k_clean = str(k).lstrip("@").lower()
        for d in dialogs:
            ent = getattr(d, "entity", None)
            if not ent:
                continue
            uname = (getattr(ent, "username", "") or "").lower().lstrip("@")
            if str(getattr(ent, "id", "")) == str(k) or (uname and uname == k_clean):
                return ent
        return SimpleNamespace(id=k if isinstance(k, int) else 0, title=str(k), username=k_clean)

    client.get_messages = AsyncMock(side_effect=_get_messages)
    client.get_entity = AsyncMock(side_effect=_resolve_lookup)
    client.get_input_entity = AsyncMock(side_effect=_resolve_lookup)
    return client


def test_parse_episode_release_and_show_cleaning():
    p1 = parse_episode_release(
        "SKLink Office Heart Beat (2025) S02 EP 77 80 COMBINED 1080p WEB-DL HEVC.mkv",
        file_size=2_300_000_000,
    )
    assert p1.is_series is True
    assert p1.show_title == "Heart Beat"
    assert p1.normalized_title == "heartbeat"
    assert p1.season == 2
    assert p1.episode_start == 77
    assert p1.episode_end == 80
    assert p1.episode_label == "S02E77-80"
    assert p1.resolution == 1080
    assert "WEB-DL" in p1.quality_label
    assert "HEVC" in p1.quality_label

    p2 = parse_episode_release("Heart Beat S03 EP 01 700 MB 720p.mkv", file_size=700_000_000)
    assert p2.season == 3
    assert p2.episode_start == 1
    assert p2.episode_end == 1
    assert p2.resolution == 720

    _, q_label, _ = compute_quality_rank("Heart Beat S03E02.mp4", file_size=1_200_000_000, video_width=1920, video_height=1080)
    assert "1080p" in q_label

    assert clean_show_title("@MoviesHub Heart.Beat (2025) S03E05") == "Heart Beat"


def test_scan_picks_highest_quality_across_chats_and_upgrades_later(tmp_path):
    async def _run():
        tracker = SeriesTrackerService(db_path=tmp_path / "tracker.db")
        try:
            rule = await tracker.upsert_rule(
                title="Heart Beat",
                last_season=2,
                last_episode=80,
                quality_wait_secs=0,
                auto_notify=True,
                auto_save_me=True,
                auto_download=True,
            )

            ch_low = SimpleNamespace(id=-100111, title="Fast Releases", username="fastrel")
            ch_high = SimpleNamespace(id=-100222, title="HD Hub", username="hdhub")
            dialogs = [
                SimpleNamespace(entity=ch_low, name="Fast Releases", id=-100111),
                SimpleNamespace(entity=ch_high, name="HD Hub", id=-100222),
            ]

            msgs_scan_1 = {
                -100111: [
                    _make_video_msg(10, "Heart Beat S02 EP 80 1080p.mkv"),
                    _make_video_msg(11, "Heart Beat S03 EP 01 480p.mkv", size=200 * 1024 * 1024),
                    _make_video_msg(12, "True Love S03 EP 01 1080p.mkv", size=900 * 1024 * 1024),
                ],
                -100222: [
                    _make_video_msg(21, "SKLink Office Heart Beat (2025) S03 EP 01 720p WEBRip.mkv", size=450 * 1024 * 1024),
                    _make_video_msg(22, "SonyTamizh Heart Beat S03E01 1080p WEB-DL HEVC.mkv", size=850 * 1024 * 1024),
                    _make_video_msg(23, "Heart Beat S03E01 Subtitle.srt", size=50 * 1024),
                ],
            }
            client = _make_fake_client(dialogs_data=dialogs, messages_by_chat=msgs_scan_1)

            emitted = []
            with patch("app.services.series_tracker.send_desktop_notification") as mock_notif, \
                 patch("app.services.series_tracker.auto_send", new=AsyncMock(return_value=("fdm", True))) as mock_fdm, \
                 patch.object(tracker, "_emit_state_update", side_effect=lambda ev, payload, uid: emitted.append((ev, payload))):

                res1 = await tracker.scan_now(client=client)
                assert res1["matched"] == 1
                det = res1["detections"][0]
                assert det["episode_label"] == "S03E01"
                assert det["message_id"] == 22
                assert det["resolution"] == 1080
                assert det["saved_to_me"] is True
                assert det["auto_downloaded"] is True
                assert det["manager_used"] == "fdm"
                assert client.forward_messages.await_count == 1
                assert mock_fdm.await_count == 1
                assert mock_notif.call_count == 1
                assert any(ev == "series_tracker:episode_detected" for ev, _ in emitted)

                msgs_scan_1[-100111].append(_make_video_msg(15, "Heart Beat S03E01 720p.mkv", size=400 * 1024 * 1024))
                res2 = await tracker.scan_now(client=client)
                assert res2["matched"] == 0
                assert client.forward_messages.await_count == 1

                msgs_scan_1[-100222].append(_make_video_msg(29, "Heart Beat S03E01 2160p 4K WEB-DL HEVC.mkv", size=2_200_000_000))
                res3 = await tracker.scan_now(client=client)
                assert res3["matched"] == 1
                upgraded = res3["detections"][0]
                assert upgraded["status"] == "upgraded"
                assert upgraded["upgrade_count"] == 1
                assert upgraded["resolution"] == 2160
                assert "1080p" in (upgraded["previous_quality_label"] or "")
                assert client.forward_messages.await_count == 2
                assert mock_fdm.await_count == 2
                assert any(ev == "series_tracker:episode_upgraded" for ev, _ in emitted)

                watched = await tracker.mark_detection_watched(upgraded["id"])
                assert watched["status"] == "watched"
                updated_rule = await tracker.get_rule(rule["id"])
                assert (updated_rule["last_season"], updated_rule["last_episode"]) == (3, 1)
        finally:
            await tracker.stop()

    asyncio.run(_run())


def test_live_event_processing_and_self_forward_guard(tmp_path):
    async def _run():
        tracker = SeriesTrackerService(db_path=tmp_path / "live.db")
        try:
            await tracker.upsert_rule(
                title="Heart Beat",
                last_season=2,
                last_episode=80,
                quality_wait_secs=0,
                auto_save_me=True,
                auto_download=False,
            )
            client = _make_fake_client(my_id=55555)
            tracker.attach_to_client(client)

            chat = SimpleNamespace(id=-100999, title="Series Drops", username="seriesdrops")
            ev = SimpleNamespace(
                chat_id=-100999,
                chat=chat,
                message=_make_video_msg(101, "Heart Beat EP81 1080p.mkv", size=600 * 1024 * 1024),
            )
            with patch("app.services.series_tracker.send_desktop_notification"), \
                 patch.object(tracker, "_emit_state_update", new=AsyncMock()):
                matched = await tracker.process_incoming_event(ev, client=client)
                assert matched == 1

            detections = await tracker.list_detections()
            assert len(detections) == 1
            assert detections[0]["episode_label"] == "S02E81"
            fwd_id = detections[0]["saved_me_message_id"]
            assert fwd_id in tracker._our_forwarded_me_ids

            me_chat = SimpleNamespace(id=55555, first_name="Saved", username="tester")
            self_ev = SimpleNamespace(
                chat_id=55555,
                chat=me_chat,
                message=_make_video_msg(fwd_id, "Heart Beat EP81 1080p.mkv"),
            )
            assert await tracker.process_incoming_event(self_ev, client=client) == 0
        finally:
            await tracker.stop()

    asyncio.run(_run())


def test_single_word_show_and_channel_scope_isolation(tmp_path):
    async def _run():
        tracker = SeriesTrackerService(db_path=tmp_path / "scope.db")
        try:
            await tracker.upsert_rule(
                title="Love",
                last_season=1,
                last_episode=2,
                min_quality=720,
                source_channels=["@LoveChannel"],
                quality_wait_secs=0,
            )

            allowed_ch = SimpleNamespace(id=-100300, title="Love Channel", username="LoveChannel")
            other_ch = SimpleNamespace(id=-100301, title="Other", username="OtherChannel")
            dialogs = [
                SimpleNamespace(entity=other_ch, name="Other", id=-100301),
                SimpleNamespace(entity=allowed_ch, name="Love Channel", id=-100300),
            ]
            msgs = {
                -100301: [_make_video_msg(1, "Love S01E03 1080p.mkv")],
                -100300: [
                    _make_video_msg(2, "True Love S01E03 1080p.mkv"),
                    _make_video_msg(3, "Love S01E03 480p.mkv"),
                    _make_video_msg(4, "Love S01E03 720p.mkv"),
                ],
            }
            client = _make_fake_client(dialogs_data=dialogs, messages_by_chat=msgs)

            with patch("app.services.series_tracker.send_desktop_notification"), \
                 patch.object(tracker, "_emit_state_update", new=AsyncMock()):
                res = await tracker.scan_now(client=client)
                assert res["scanned_chats"] == 1
                assert res["matched"] == 1
                assert res["detections"][0]["message_id"] == 4
        finally:
            await tracker.stop()

    asyncio.run(_run())


def test_series_tracker_api_routes_and_auth_gate(tmp_path):
    from app.routes import series_tracker as st_route

    isolated = SeriesTrackerService(db_path=tmp_path / "api_tracker.db")
    fake_client = _make_fake_client(
        dialogs_data=[
            SimpleNamespace(
                entity=SimpleNamespace(id=-100444, title="Cinema Drops", username="cinemadrops"),
                name="Cinema Drops",
                id=-100444,
            )
        ],
        messages_by_chat={
            -100444: [
                _make_video_msg(50, "Heart Beat S03E02 1080p WEB-DL.mkv", size=950 * 1024 * 1024),
            ]
        },
    )

    with patch.object(st_route, "series_tracker", isolated), \
         patch("app.routes.series_tracker._resolve_caller_scope", new=AsyncMock(return_value=("default", fake_client))), \
         patch("app.services.series_tracker.send_desktop_notification"), \
         patch("app.services.series_tracker.auto_send", new=AsyncMock(return_value=("fdm", True))):

        with TestClient(app) as tc:
            unauth = tc.get("/api/series-tracker/state", headers={"X-Forwarded-For": "203.0.113.10"})
            assert unauth.status_code in (401, 403)

            res = tc.post(
                "/api/series-tracker/rules",
                json={
                    "title": "Heart Beat",
                    "last_season": 2,
                    "last_episode": 80,
                    "quality_wait_secs": 0,
                    "auto_save_me": True,
                    "auto_download": False,
                    "scan_now": True,
                },
            )
            assert res.status_code == 200
            body = res.json()
            assert body["success"] is True
            rule_id = body["rule"]["id"]
            assert body["scan"]["matched"] == 1

            state = tc.get("/api/series-tracker/state").json()
            assert len(state["rules"]) == 1
            assert len(state["detections"]) == 1
            det_id = state["detections"][0]["id"]

            dl_res = tc.post(f"/api/series-tracker/detections/{det_id}/actions/download")
            assert dl_res.status_code == 200
            assert dl_res.json()["detection"]["auto_downloaded"] is True

            patch_res = tc.patch(f"/api/series-tracker/rules/{rule_id}", json={"enabled": False})
            assert patch_res.status_code == 200
            assert patch_res.json()["rule"]["enabled"] is False

            del_res = tc.delete(f"/api/series-tracker/rules/{rule_id}")
            assert del_res.status_code == 200
            assert tc.get("/api/series-tracker/rules").json() == []


def test_real_world_telegram_patterns_and_bitrate_inference():
    p_paren = parse_episode_release("Heart beat (2026) S03 EP (73-76) HQ HDRip.mkv", file_size=900_000_000)
    assert p_paren.is_series is True
    assert p_paren.show_title == "Heart beat"
    assert p_paren.season == 3
    assert p_paren.episode_start == 73
    assert p_paren.episode_end == 76
    assert p_paren.episode_label == "S03E73-76"

    p_glued = parse_episode_release("ViP LinkZz Celebrity Master Chef (2026) S01 EP15Tamil.mkv", file_size=750_000_000)
    assert p_glued.is_series is True
    assert p_glued.normalized_title == "celebritymasterchef"
    assert p_glued.season == 1
    assert p_glued.episode_start == 15

    p_trunc = parse_episode_release("Celebrity Master Chef (2026) S01 EP29 Tamil TRUE WEB-DL - 10.mkv", file_size=1_554_258_111)
    assert p_trunc.is_series is True
    assert p_trunc.episode_start == 29
    assert p_trunc.episode_end == 29
    assert p_trunc.resolution == 1080
    assert "WEB-DL" in p_trunc.quality_label

    p_bps = parse_episode_release(
        "CineTamilOfficial Celebrity Master Chef (2026) S01 EP33 TRUE.mkv",
        file_size=1_290_194_998,
        duration=3290,
    )
    assert p_bps.is_series is True
    assert p_bps.resolution == 1080
    assert p_bps.episode_start == 33

    p_cap = parse_episode_release(
        "video_228.mp4",
        file_size=520_000_000,
        caption="1. Heart beat (2026) S03 EP (73-76) 1080p WEB-DL",
    )
    assert p_cap.is_series is True
    assert p_cap.normalized_title == "heartbeat"
    assert p_cap.season == 3
    assert p_cap.episode_start == 73
    assert p_cap.episode_end == 76
    assert p_cap.resolution == 1080

    p_trailer = parse_episode_release("Heart Beat Season 4 Official Teaser 1080p.mp4", file_size=50_000_000)
    assert p_trailer.is_series is False

    p_pack = parse_episode_release("Heart Beat S04 Complete 1080p WEB-DL.mkv", file_size=4_000_000_000)
    assert p_pack.is_series is True
    assert p_pack.season == 4
    assert p_pack.episode_start == 0
    assert p_pack.episode_end == 0
    assert p_pack.episode_label == "S04 Complete"


# dont drop untagged hd releases just because quality tokens are missing from the filename
def test_untagged_hd_not_dropped_by_min_quality_and_chronological_archived_global_scan(tmp_path):
    async def _run():
        tracker = SeriesTrackerService(db_path=tmp_path / "realworld.db")
        try:
            rule_hb = await tracker.upsert_rule(
                title="Heart Beat",
                last_season=3,
                last_episode=72,
                min_quality=720,
                quality_wait_secs=0,
                auto_save_me=True,
                auto_download=False,
            )
            rule_chef = await tracker.upsert_rule(
                title="Celebrity Master Chef",
                last_season=1,
                last_episode=28,
                min_quality=720,
                quality_wait_secs=0,
                auto_save_me=True,
                auto_download=False,
            )

            ch_onlyhd = SimpleNamespace(id=-1002348798377, title="ONLYHD4U", username="ONLYHD4U")
            ch_chef_arch = SimpleNamespace(id=-1004368436938, title="Celebrity Master Chef Tamil", username="cinetamil")
            ch_bot_deep = SimpleNamespace(id=8564928510, title="SkxMovie Bot", username="SkxMoviezs_Bot")

            main_dialogs = [SimpleNamespace(entity=ch_onlyhd, name="ONLYHD4U", id=-1002348798377)]
            archived_dialogs = [SimpleNamespace(entity=ch_chef_arch, name="Celebrity Master Chef Tamil", id=-1004368436938)]

            msgs_by_chat = {
                -1002348798377: [
                    _make_video_msg(11994, "ONLYHD4U Heart Beat S03E76 A Birthday to Remember.mkv", size=130_925_736, duration=0),
                    _make_video_msg(11989, "ONLYHD4U Heart Beat S03E76 A Birthday to Remember.mkv", size=245_373_109, duration=0),
                    _make_video_msg(11984, "ONLYHD4U Heart Beat S03E76 A Birthday to Remember.mkv", size=503_427_857, duration=0),
                    _make_video_msg(11983, "ONLYHD4U Heart Beat S03E75 A Painful Reminder.mkv", size=319_602_961, duration=0),
                    _make_video_msg(11982, "ONLYHD4U Heart Beat S03E74 Uncertain Celebrations.mkv", size=396_644_840, duration=0),
                    _make_video_msg(11981, "ONLYHD4U Heart Beat S03E73 Under Watch.mkv", size=324_779_406, duration=0),
                ],
                -1004368436938: [
                    _make_video_msg(232, "CineTamilOfficial Celebrity Master Chef (2026) S01 EP33 TRUE.mkv", size=1_290_194_998, duration=3290),
                    _make_video_msg(219, "CineTamilOfficial Celebrity Master Chef (2026) S01 EP32 TRUE.mkv", size=1_620_638_801, duration=4147),
                ],
            }
            global_search_msgs = [
                _make_video_msg(
                    15223,
                    "Celebrity Master Chef (2026) S01 EP29 Tamil TRUE WEB-DL - 10.mkv",
                    size=1_554_258_111,
                    duration=3200,
                    chat_id=8564928510,
                    chat=ch_bot_deep,
                )
            ]

            client = _make_fake_client(dialogs_data=main_dialogs, messages_by_chat=msgs_by_chat)

            async def _get_dialogs(limit=80, folder=None):
                if folder == 1:
                    return archived_dialogs[:limit]
                return main_dialogs[:limit]

            async def _get_messages(entity, limit=50, search=None):
                if entity is None and search:
                    q = search.lower()
                    return [m for m in global_search_msgs if q in (m.file.name or "").lower()][:limit]
                eid = getattr(entity, "id", entity)
                return list(msgs_by_chat.get(eid, []))[:limit]

            client.get_dialogs = AsyncMock(side_effect=_get_dialogs)
            client.get_messages = AsyncMock(side_effect=_get_messages)

            with patch("app.services.series_tracker.send_desktop_notification"), \
                 patch.object(tracker, "_emit_state_update", new=AsyncMock()):
                res = await tracker.scan_now(client=client)

            assert res["matched"] == 7
            hb_dets = [d for d in res["detections"] if d["rule_id"] == rule_hb["id"]]
            assert [d["episode_label"] for d in hb_dets] == ["S03E73", "S03E74", "S03E75", "S03E76"]
            assert hb_dets[-1]["message_id"] == 11984

            chef_dets = [d for d in res["detections"] if d["rule_id"] == rule_chef["id"]]
            assert [d["episode_label"] for d in chef_dets] == ["S01E29", "S01E32", "S01E33"]
            assert all(d["resolution"] == 1080 for d in chef_dets)

            marked = await tracker.mark_rule_watched(rule_hb["id"])
            assert marked == 4
            updated_hb = await tracker.get_rule(rule_hb["id"])
            assert (updated_hb["last_season"], updated_hb["last_episode"]) == (3, 76)

            cleared = await tracker.clear_watched_detections(rule_id=rule_hb["id"])
            assert cleared == 4
        finally:
            await tracker.stop()

    asyncio.run(_run())


def test_series_tracker_extended_api_endpoints(tmp_path):
    from app.routes import series_tracker as st_route

    isolated = SeriesTrackerService(db_path=tmp_path / "ext_api.db")
    ch = SimpleNamespace(id=-100777, title="Series Drops", username="seriesdrops")
    msgs = {
        -100777: [
            _make_video_msg(1, "Heart Beat S03E73 1080p.mkv", size=600 * 1024 * 1024),
            _make_video_msg(2, "Heart Beat S03E74 1080p.mkv", size=610 * 1024 * 1024),
        ]
    }
    fake_client = _make_fake_client(
        dialogs_data=[SimpleNamespace(entity=ch, name="Series Drops", id=-100777)],
        messages_by_chat=msgs,
    )

    with patch.object(st_route, "series_tracker", isolated), \
         patch("app.routes.series_tracker._resolve_caller_scope", new=AsyncMock(return_value=("default", fake_client))), \
         patch("app.services.series_tracker.send_desktop_notification"), \
         patch("app.services.series_tracker.auto_send", new=AsyncMock(return_value=("fdm", True))):

        with TestClient(app) as tc:
            res = tc.post(
                "/api/series-tracker/rules",
                json={"title": "Heart Beat", "last_season": 3, "last_episode": 75, "quality_wait_secs": 0, "scan_now": True},
            )
            assert res.status_code == 200
            rule_id = res.json()["rule"]["id"]
            assert res.json()["scan"]["matched"] == 0

            patch_res = tc.patch(
                f"/api/series-tracker/rules/{rule_id}",
                json={"last_episode": 72, "scan_now": True},
            )
            assert patch_res.status_code == 200
            assert patch_res.json()["scan"]["matched"] == 2

            mark_res = tc.post(f"/api/series-tracker/rules/{rule_id}/mark-watched")
            assert mark_res.status_code == 200
            assert mark_res.json()["marked_count"] == 2
            assert mark_res.json()["rule"]["last_episode"] == 74

            clear_res = tc.post(f"/api/series-tracker/detections/clear-watched?rule_id={rule_id}")
            assert clear_res.status_code == 200
            assert clear_res.json()["cleared"] == 2

            msgs[-100777].append(_make_video_msg(3, "Heart Beat S03E75 1080p.mkv", size=620 * 1024 * 1024))
            scan_res = tc.post("/api/series-tracker/scan", json={"rule_id": rule_id})
            assert scan_res.status_code == 200
            assert scan_res.json()["matched"] == 1
            det_id = scan_res.json()["detections"][0]["id"]

            del_det = tc.delete(f"/api/series-tracker/detections/{det_id}")
            assert del_det.status_code == 200
            assert tc.get("/api/series-tracker/state").json()["detections"] == []


# keep dual-cursor backfill idempotent and auto-clear watched flags when playback finishes
def test_dual_cursor_backfill_pack_dedup_sniffer_feed_and_playback_autoclear(tmp_path):
    async def _run():
        from app.services import playback_tracker as pt_mod
        from app.services import series_tracker as st_mod
        from app.services.sniffer_service import sniffer_service

        tracker = SeriesTrackerService(db_path=tmp_path / "grill_me.db")
        orig_feed = list(sniffer_service.recent_feed)
        try:
            rule = await tracker.upsert_rule(
                title="Heart Beat",
                last_season=3,
                last_episode=72,
                min_quality=720,
                quality_wait_secs=0,
                auto_save_me=False,
                auto_download=False,
            )
            assert (rule["last_season"], rule["last_episode"]) == (3, 72)
            assert (rule["fetched_season"], rule["fetched_episode"]) == (3, 72)

            ch = SimpleNamespace(id=-100555, title="Series Hub", username="serieshub")
            msgs = {
                -100555: [
                    _make_video_msg(10, "Heart Beat S03E76 1080p.mkv", size=600 * 1024 * 1024),
                ]
            }
            client = _make_fake_client(
                dialogs_data=[SimpleNamespace(entity=ch, name="Series Hub", id=-100555)],
                messages_by_chat=msgs,
            )

            with patch("app.services.series_tracker.send_desktop_notification"), \
                 patch.object(tracker, "_emit_state_update", new=AsyncMock()), \
                 patch.object(sniffer_service, "_emit_feed_update", wraps=sniffer_service._emit_feed_update) as mock_feed:

                res1 = await tracker.scan_now(client=client)
                assert res1["matched"] == 1
                r1 = await tracker.get_rule(rule["id"])
                assert (r1["last_season"], r1["last_episode"]) == (3, 72)
                assert (r1["fetched_season"], r1["fetched_episode"]) == (3, 76)
                assert mock_feed.call_count == 1
                assert any(x["message_id"] == 10 and x["chat_id"] == "-100555" for x in sniffer_service.recent_feed)

                msgs[-100555].extend([
                    _make_video_msg(11, "Heart Beat S03E73 1080p.mkv", size=580 * 1024 * 1024),
                    _make_video_msg(12, "Heart Beat S03E74 1080p.mkv", size=590 * 1024 * 1024),
                ])
                res2 = await tracker.scan_now(client=client)
                assert res2["matched"] == 2
                assert [d["episode_label"] for d in res2["detections"]] == ["S03E73", "S03E74"]

                msgs[-100555].append(_make_video_msg(13, "Heart Beat S03E73-74 720p.mkv", size=700 * 1024 * 1024))
                res3 = await tracker.scan_now(client=client)
                assert res3["matched"] == 0

                updated = await tracker.update_rule(rule["id"], patch={"last_episode": 73})
                assert updated["last_episode"] == 73
                active_labels = [d["episode_label"] for d in await tracker.list_detections() if d["status"] != "watched"]
                assert active_labels == ["S03E76", "S03E74"] or set(active_labels) == {"S03E74", "S03E76"}

                pb = pt_mod.playback_tracker
                with patch.object(st_mod, "series_tracker", tracker):
                    await pb.aupdate_progress(
                        chat_id="-100555",
                        message_id=12,
                        filename="Heart Beat S03E74 1080p.mkv",
                        last_position_seconds=990.0,
                        duration_seconds=1000.0,
                        file_size=590 * 1024 * 1024,
                    )

                active_after_pb = [d["episode_label"] for d in await tracker.list_detections() if d["status"] != "watched"]
                assert active_after_pb == ["S03E76"]
                r_final = await tracker.get_rule(rule["id"])
                assert (r_final["last_season"], r_final["last_episode"]) == (3, 74)
                assert (r_final["fetched_season"], r_final["fetched_episode"]) == (3, 76)
        finally:
            sniffer_service.recent_feed = orig_feed
            await tracker.stop()

    asyncio.run(_run())


def test_playback_90_percent_title_se_autoupdate_and_monotonic_rewatch(tmp_path):
    async def _run():
        from app.services import playback_tracker as pt_mod
        from app.services import series_tracker as st_mod

        tracker = SeriesTrackerService(db_path=tmp_path / "pb90.db")
        emitted = []
        try:
            rule = await tracker.upsert_rule(
                title="Heart Beat",
                aliases=["HB"],
                last_season=3,
                last_episode=72,
                quality_wait_secs=0,
                auto_save_me=False,
                auto_download=False,
            )

            ch = SimpleNamespace(id=-100555, title="Series Hub", username="serieshub")
            msgs = {-100555: [_make_video_msg(101, "Heart Beat S03E73 1080p.mkv", size=600 * 1024 * 1024)]}
            client = _make_fake_client(
                dialogs_data=[SimpleNamespace(entity=ch, name="Series Hub", id=-100555)],
                messages_by_chat=msgs,
            )
            with patch("app.services.series_tracker.send_desktop_notification"), \
                 patch.object(tracker, "_emit_state_update", side_effect=lambda ev, payload, uid: emitted.append((ev, payload))):
                await tracker.scan_now(client=client)

                pb = pt_mod.playback_tracker
                with patch.object(st_mod, "series_tracker", tracker):
                    await pb.aupdate_progress(
                        chat_id="-100999",
                        message_id=5001,
                        filename="Heart Beat S03E75 1080p.mkv",
                        last_position_seconds=890.0,
                        duration_seconds=1000.0,
                        file_size=500 * 1024 * 1024,
                    )
                    r_89 = await tracker.get_rule(rule["id"])
                    assert (r_89["last_season"], r_89["last_episode"]) == (3, 72)

                    await pb.aupdate_progress(
                        chat_id="-100999",
                        message_id=5002,
                        filename="Heart Beat S03E75 1080p.mkv",
                        last_position_seconds=900.0,
                        duration_seconds=1000.0,
                        file_size=500 * 1024 * 1024,
                    )
                    r_90 = await tracker.get_rule(rule["id"])
                    assert (r_90["last_season"], r_90["last_episode"]) == (3, 75)
                    dets = await tracker.list_detections(rule_id=rule["id"])
                    assert all(d["status"] == "watched" for d in dets)
                    assert any(
                        ev == "series_tracker:rules_updated" and payload.get("rule", {}).get("last_episode") == 75
                        for ev, payload in emitted
                    )

                    emitted.clear()
                    await pb.aupdate_progress(
                        chat_id="-100999",
                        message_id=5003,
                        filename="HB S03E71 720p.mkv",
                        last_position_seconds=950.0,
                        duration_seconds=1000.0,
                        file_size=400 * 1024 * 1024,
                    )
                    r_rewatch = await tracker.get_rule(rule["id"])
                    assert (r_rewatch["last_season"], r_rewatch["last_episode"]) == (3, 75)
                    assert emitted == []
        finally:
            await tracker.stop()

    asyncio.run(_run())


def test_playback_history_sync_on_create_and_refresh(tmp_path):
    async def _run():
        import sqlite3

        db_file = tmp_path / "sync_hist.db"
        tracker = SeriesTrackerService(db_path=db_file)
        try:
            with sqlite3.connect(str(db_file)) as conn:
                conn.execute(
                    """
                    CREATE TABLE IF NOT EXISTS playback_history (
                        id TEXT PRIMARY KEY,
                        user_id TEXT DEFAULT 'default',
                        chat_id TEXT NOT NULL,
                        message_id INTEGER NOT NULL,
                        filename TEXT NOT NULL,
                        display_title TEXT,
                        file_size INTEGER DEFAULT 0,
                        duration_seconds REAL DEFAULT 0,
                        last_position_seconds REAL DEFAULT 0,
                        progress_percent REAL DEFAULT 0,
                        last_watched_at REAL NOT NULL,
                        is_series INTEGER DEFAULT 0,
                        series_title TEXT,
                        season_num INTEGER,
                        episode_num INTEGER,
                        thumbnail_url TEXT,
                        last_chunk_index INTEGER DEFAULT 0,
                        last_byte_offset INTEGER DEFAULT 0
                    )
                    """
                )
                conn.execute(
                    """
                    INSERT INTO playback_history
                        (id, user_id, chat_id, message_id, filename, display_title, progress_percent, last_watched_at)
                    VALUES
                        ('h1', 'default', '-100111', 1, 'Severance S02E04 1080p.mkv', 'Severance S02E04', 92.5, 1000.0),
                        ('h2', 'default', '-100111', 2, 'Severance S02E06 1080p.mkv', 'Severance S02E06', 84.0, 1001.0)
                    """
                )
                conn.commit()

            rule = await tracker.upsert_rule(title="Severance", last_season=2, last_episode=1)
            assert (rule["last_season"], rule["last_episode"]) == (2, 4)

            with sqlite3.connect(str(db_file)) as conn:
                conn.execute(
                    """
                    INSERT INTO playback_history
                        (id, user_id, chat_id, message_id, filename, display_title, progress_percent, last_watched_at)
                    VALUES
                        ('h3', 'default', '-100111', 3, 'Severance S02E07 1080p.mkv', 'Severance S02E07', 91.0, 1002.0)
                    """
                )
                conn.commit()

            updated = await tracker.sync_watched_from_playback_history()
            assert len(updated) == 1
            assert (updated[0]["last_season"], updated[0]["last_episode"]) == (2, 7)
        finally:
            await tracker.stop()

    asyncio.run(_run())


def test_flood_wait_backoff_jitter_cooldown_and_reset(tmp_path):
    async def _run():
        from telethon import errors
        from app.services import series_tracker as st_mod

        tracker = SeriesTrackerService(db_path=tmp_path / "fw.db")
        tracker.scan_interval_secs = 300
        try:
            await tracker.upsert_rule(
                title="Heart Beat",
                last_season=3,
                last_episode=1,
                quality_wait_secs=0,
                auto_save_me=False,
                auto_download=False,
            )

            ch1 = SimpleNamespace(id=-100101, title="Channel One", username="chone")
            ch2 = SimpleNamespace(id=-100102, title="Channel Two", username="chtwo")
            dialogs = [
                SimpleNamespace(entity=ch1, name="Channel One", id=-100101),
                SimpleNamespace(entity=ch2, name="Channel Two", id=-100102),
            ]
            client = _make_fake_client(dialogs_data=dialogs, messages_by_chat={})
            tracker._clients["default"] = client

            fw_err = errors.FloodWaitError(request=None, capture=7)
            client.get_messages = AsyncMock(side_effect=fw_err)

            with patch.object(st_mod.random, "uniform", return_value=2.0), \
                 patch.object(tracker, "_emit_state_update", new=AsyncMock()):
                res1 = await tracker.scan_now(client=client)
                assert res1["scanned_chats"] == 1
                assert tracker._flood_wait_streak_by_user["default"] == 1
                assert tracker.last_scan_stats["last_error"] == "FloodWait (7s)"
                assert tracker._compute_next_scan_delay() == 600.0
                calls_before = client.get_messages.await_count
                res_cd = await tracker.scan_now(client=client)
                assert res_cd["reason"] == "flood_wait_cooldown"
                assert res_cd["cooldown_remaining"] > 0
                assert client.get_messages.await_count == calls_before

                tracker._flood_wait_until_by_user["default"] = 0.0
                await tracker.scan_now(client=client)
                assert tracker._flood_wait_streak_by_user["default"] == 2
                assert tracker._compute_next_scan_delay() == 1200.0

                tracker._flood_wait_until_by_user["default"] = 0.0
                client.get_messages = AsyncMock(return_value=[])
                res_ok = await tracker.scan_now(client=client)
                assert res_ok["scanned_chats"] == 2
                assert "default" not in tracker._flood_wait_streak_by_user
                assert tracker._compute_next_scan_delay() == 300.0
        finally:
            await tracker.stop()

    asyncio.run(_run())


def test_flood_wait_during_dialog_enumeration_aborts_sweep(tmp_path):
    async def _run():
        from telethon import errors
        from app.services import series_tracker as st_mod

        tracker = SeriesTrackerService(db_path=tmp_path / "fw_dialogs.db")
        tracker.scan_interval_secs = 300
        try:
            await tracker.upsert_rule(
                title="Heart Beat",
                last_season=3,
                last_episode=1,
                quality_wait_secs=0,
                auto_save_me=False,
                auto_download=False,
            )

            client = _make_fake_client(dialogs_data=[], messages_by_chat={})
            fw_err = errors.FloodWaitError(request=None, capture=12)
            client.get_dialogs = AsyncMock(side_effect=fw_err)
            client.get_messages = AsyncMock(return_value=[])

            with patch.object(st_mod.random, "uniform", return_value=1.5), \
                 patch.object(tracker, "_emit_state_update", new=AsyncMock()):
                res = await tracker.scan_now(client=client)
                assert res["scanned_chats"] == 0
                assert client.get_messages.await_count == 0
                assert tracker._flood_wait_streak_by_user["default"] == 1
                assert tracker.last_scan_stats["last_error"] == "FloodWait (12s)"
                assert tracker._compute_next_scan_delay() == 600.0
        finally:
            await tracker.stop()

    asyncio.run(_run())


def test_glow_persists_until_all_unwatched_episodes_complete(tmp_path):
    import sqlite3
    import time
    from app.routes import series_tracker as st_route

    db_file = tmp_path / "unwatched_glow.db"
    isolated = SeriesTrackerService(db_path=db_file)
    ch = SimpleNamespace(id=-100888, title="Glow Test Ch", username="glowtestch")
    msgs = {
        -100888: [
            _make_video_msg(1, "Heart Beat S03E01 720p.mkv", size=350 * 1024 * 1024),
            _make_video_msg(2, "Heart Beat S03E02 1080p.mkv", size=500 * 1024 * 1024),
            _make_video_msg(3, "The Court S01E01 1080p.mkv", size=500 * 1024 * 1024),
        ]
    }
    fake_client = _make_fake_client(
        dialogs_data=[SimpleNamespace(entity=ch, name="Glow Test Ch", id=-100888)],
        messages_by_chat=msgs,
    )
    emitted = []

    async def _capture_emit(event, payload, user_id):
        emitted.append((event, payload, user_id))

    with patch.object(st_route, "series_tracker", isolated), \
         patch("app.routes.series_tracker._resolve_caller_scope", new=AsyncMock(return_value=("default", fake_client))), \
         patch.object(isolated, "_emit_state_update", side_effect=_capture_emit), \
         patch("app.services.series_tracker.send_desktop_notification"), \
         patch("app.services.series_tracker.auto_send", new=AsyncMock(return_value=("fdm", True))):

        with TestClient(app) as tc:
            # Default state on newly created rules
            r_hb = tc.post(
                "/api/series-tracker/rules",
                json={"title": "Heart Beat", "last_season": 3, "last_episode": 0, "quality_wait_secs": 0, "scan_now": False},
            ).json()["rule"]
            r_ct = tc.post(
                "/api/series-tracker/rules",
                json={"title": "The Court", "last_season": 1, "last_episode": 0, "quality_wait_secs": 0, "scan_now": False},
            ).json()["rule"]
            assert r_hb["unseen_count"] == 0
            assert r_hb["has_new_episodes"] is False

            # Click-to-dismiss mark-seen endpoints are removed
            assert tc.post(f"/api/series-tracker/rules/{r_hb['id']}/mark-seen").status_code in (404, 405)
            assert tc.post("/api/series-tracker/rules/mark-all-seen").status_code in (404, 405)

            # New detections glow and emit fresh rule payload
            scan1 = tc.post("/api/series-tracker/scan").json()
            assert scan1["matched"] == 3
            state1 = tc.get("/api/series-tracker/state").json()
            rules1 = {r["id"]: r for r in state1["rules"]}
            assert rules1[r_hb["id"]]["unseen_count"] == 2
            assert rules1[r_hb["id"]]["has_new_episodes"] is True
            assert rules1[r_ct["id"]]["unseen_count"] == 1
            assert rules1[r_ct["id"]]["has_new_episodes"] is True

            det_events = [p for ev, p, _ in emitted if ev == "series_tracker:episode_detected"]
            assert any(p["rule"]["id"] == r_hb["id"] and p["rule"]["has_new_episodes"] is True for p in det_events)

            # Even a legacy non-zero/future last_seen_at must NOT suppress glow while unwatched episodes exist
            with sqlite3.connect(str(db_file)) as conn:
                conn.execute(
                    "UPDATE tracked_series SET last_seen_at = ? WHERE id = ?;",
                    (time.time() + 86400.0, r_hb["id"]),
                )
                conn.commit()
            reloaded = {r["id"]: r for r in tc.get("/api/series-tracker/state").json()["rules"]}
            assert reloaded[r_hb["id"]]["unseen_count"] == 2
            assert reloaded[r_hb["id"]]["has_new_episodes"] is True

            # Quality upgrade stays glowing because the episode is still unwatched
            emitted.clear()
            msgs[-100888].append(_make_video_msg(4, "Heart Beat S03E01 1080p WEB-DL.mkv", size=900 * 1024 * 1024))
            upg_scan = tc.post("/api/series-tracker/scan", json={"rule_id": r_hb["id"]}).json()
            assert upg_scan["matched"] == 1
            assert upg_scan["detections"][0]["status"] == "upgraded"
            hb_after_upg = {r["id"]: r for r in tc.get("/api/series-tracker/state").json()["rules"]}[r_hb["id"]]
            assert hb_after_upg["unseen_count"] == 2
            assert hb_after_upg["has_new_episodes"] is True
            upg_events = [p for ev, p, _ in emitted if ev == "series_tracker:episode_upgraded"]
            assert len(upg_events) == 1
            assert upg_events[0]["rule"]["has_new_episodes"] is True

            # Mark episodes watched one by one: glow drops count but stays ON until the last one completes
            hb_dets = sorted(
                [d for d in tc.get("/api/series-tracker/state").json()["detections"] if d["rule_id"] == r_hb["id"]],
                key=lambda d: d["episode_start"],
            )
            emitted.clear()
            w1 = tc.post(f"/api/series-tracker/detections/{hb_dets[0]['id']}/actions/watched").json()
            assert w1["rule"]["unseen_count"] == 1
            assert w1["rule"]["has_new_episodes"] is True
            assert any(
                ev == "series_tracker:rules_updated"
                and p.get("rule_id") == r_hb["id"]
                and p["rule"]["unseen_count"] == 1
                and p["rule"]["has_new_episodes"] is True
                for ev, p, _ in emitted
            )

            emitted.clear()
            w2 = tc.post(f"/api/series-tracker/detections/{hb_dets[1]['id']}/actions/watched").json()
            assert w2["rule"]["unseen_count"] == 0
            assert w2["rule"]["has_new_episodes"] is False
            assert any(
                ev == "series_tracker:rules_updated"
                and p.get("rule_id") == r_hb["id"]
                and p["rule"]["unseen_count"] == 0
                and p["rule"]["has_new_episodes"] is False
                for ev, p, _ in emitted
            )

            # Marking a watched episode unwatched re-triggers glow immediately
            emitted.clear()
            uw = tc.post(f"/api/series-tracker/detections/{hb_dets[1]['id']}/actions/unwatch").json()
            assert uw["rule"]["unseen_count"] == 1
            assert uw["rule"]["has_new_episodes"] is True
            assert any(
                ev == "series_tracker:rules_updated"
                and p.get("rule_id") == r_hb["id"]
                and p["rule"]["unseen_count"] == 1
                and p["rule"]["has_new_episodes"] is True
                for ev, p, _ in emitted
            )

            # Deleting the last unwatched detection clears glow and emits fresh rule payload
            emitted.clear()
            del_res = tc.delete(f"/api/series-tracker/detections/{hb_dets[1]['id']}")
            assert del_res.status_code == 200
            hb_after_del = {r["id"]: r for r in tc.get("/api/series-tracker/state").json()["rules"]}[r_hb["id"]]
            assert hb_after_del["unseen_count"] == 0
            assert hb_after_del["has_new_episodes"] is False
            assert any(
                ev == "series_tracker:rules_updated"
                and p.get("reason") == "detection_deleted"
                and p.get("rule_id") == r_hb["id"]
                and p["rule"]["unseen_count"] == 0
                and p["rule"]["has_new_episodes"] is False
                for ev, p, _ in emitted
            )

            # mark-watched on The Court clears glow and emits fresh rule payload
            emitted.clear()
            ct_mark = tc.post(f"/api/series-tracker/rules/{r_ct['id']}/mark-watched").json()
            assert ct_mark["rule"]["unseen_count"] == 0
            assert ct_mark["rule"]["has_new_episodes"] is False
            assert any(
                ev == "series_tracker:rules_updated"
                and p.get("reason") == "rule_watched"
                and p.get("rule_id") == r_ct["id"]
                and p["rule"]["unseen_count"] == 0
                and p["rule"]["has_new_episodes"] is False
                for ev, p, _ in emitted
            )

            # Re-scanning after adding S03E03 re-detects deleted S03E02 (cutoff rolled back by unwatch) + S03E03
            msgs[-100888].append(_make_video_msg(5, "Heart Beat S03E03 1080p.mkv", size=600 * 1024 * 1024))
            rescan = tc.post("/api/series-tracker/scan", json={"rule_id": r_hb["id"]}).json()
            assert rescan["matched"] == 2
            hb_final = {r["id"]: r for r in tc.get("/api/series-tracker/state").json()["rules"]}[r_hb["id"]]
            assert hb_final["unseen_count"] == 2
            assert hb_final["has_new_episodes"] is True


def test_seen_migration_leaves_last_seen_zero_for_legacy_db(tmp_path):
    import sqlite3

    db_file = tmp_path / "legacy.db"
    with sqlite3.connect(str(db_file)) as conn:
        conn.execute(
            """
            CREATE TABLE tracked_series (
                id TEXT PRIMARY KEY,
                user_id TEXT NOT NULL DEFAULT 'default',
                title TEXT NOT NULL,
                normalized_title TEXT NOT NULL,
                aliases_json TEXT NOT NULL DEFAULT '[]',
                last_season INTEGER NOT NULL DEFAULT 0,
                last_episode INTEGER NOT NULL DEFAULT 0,
                min_quality INTEGER NOT NULL DEFAULT 0,
                preferred_quality INTEGER NOT NULL DEFAULT 0,
                quality_wait_secs INTEGER NOT NULL DEFAULT 25,
                source_channels_json TEXT NOT NULL DEFAULT '[]',
                auto_notify INTEGER NOT NULL DEFAULT 1,
                auto_download INTEGER NOT NULL DEFAULT 0,
                auto_save_me INTEGER NOT NULL DEFAULT 1,
                enabled INTEGER NOT NULL DEFAULT 1,
                last_scanned_at REAL DEFAULT 0,
                created_at REAL NOT NULL,
                updated_at REAL NOT NULL
            );
            """
        )
        conn.execute(
            """
            CREATE TABLE tracked_episode_releases (
                id TEXT PRIMARY KEY,
                rule_id TEXT NOT NULL,
                user_id TEXT NOT NULL DEFAULT 'default',
                series_title TEXT NOT NULL,
                season INTEGER NOT NULL,
                episode_start INTEGER NOT NULL,
                episode_end INTEGER NOT NULL,
                episode_label TEXT NOT NULL,
                chat_id TEXT NOT NULL,
                chat_title TEXT DEFAULT '',
                message_id INTEGER NOT NULL,
                filename TEXT NOT NULL,
                clean_name TEXT NOT NULL,
                file_size INTEGER NOT NULL DEFAULT 0,
                resolution INTEGER NOT NULL DEFAULT 0,
                quality_label TEXT NOT NULL,
                quality_score INTEGER NOT NULL DEFAULT 0,
                status TEXT NOT NULL DEFAULT 'detected',
                upgrade_count INTEGER NOT NULL DEFAULT 0,
                previous_quality_label TEXT DEFAULT NULL,
                previous_filename TEXT DEFAULT NULL,
                saved_to_me INTEGER NOT NULL DEFAULT 0,
                saved_me_message_id INTEGER DEFAULT NULL,
                auto_downloaded INTEGER NOT NULL DEFAULT 0,
                manager_used TEXT DEFAULT NULL,
                posted_at REAL NOT NULL DEFAULT 0,
                detected_at REAL NOT NULL,
                updated_at REAL NOT NULL,
                UNIQUE(rule_id, season, episode_start, episode_end)
            );
            """
        )
        conn.execute(
            "INSERT INTO tracked_series (id, title, normalized_title, created_at, updated_at) VALUES ('r1', 'Alpha', 'alpha', 100.0, 100.0);"
        )
        conn.execute(
            "INSERT INTO tracked_series (id, title, normalized_title, created_at, updated_at) VALUES ('r2', 'Beta', 'beta', 100.0, 100.0);"
        )
        conn.execute(
            """
            INSERT INTO tracked_episode_releases (
                id, rule_id, series_title, season, episode_start, episode_end, episode_label,
                chat_id, message_id, filename, clean_name, quality_label, status, detected_at, updated_at
            ) VALUES ('d1', 'r1', 'Alpha', 1, 1, 1, 'S01E01', '1', 1, 'a.mkv', 'a.mkv', '1080p', 'detected', 200.0, 200.0);
            """
        )
        conn.execute(
            """
            INSERT INTO tracked_episode_releases (
                id, rule_id, series_title, season, episode_start, episode_end, episode_label,
                chat_id, message_id, filename, clean_name, quality_label, status, detected_at, updated_at
            ) VALUES ('d2', 'r2', 'Beta', 1, 1, 1, 'S01E01', '1', 2, 'b.mkv', 'b.mkv', '1080p', 'watched', 200.0, 200.0);
            """
        )
        conn.commit()

    migrated = SeriesTrackerService(db_path=db_file)
    rules = {r["id"]: r for r in asyncio.run(migrated.list_rules())}
    assert rules["r1"]["last_seen_at"] == 0.0
    assert rules["r1"]["unseen_count"] == 1
    assert rules["r1"]["has_new_episodes"] is True
    assert rules["r2"]["last_seen_at"] == 0.0
    assert rules["r2"]["unseen_count"] == 0
    assert rules["r2"]["has_new_episodes"] is False


def test_episode_variants_scan_upgrade_select_and_cleanup(tmp_path):
    import sqlite3
    from app.routes import series_tracker as st_route

    db_file = tmp_path / "variants.db"
    isolated = SeriesTrackerService(db_path=db_file)
    ch1 = SimpleNamespace(id=-100901, title="Ch Alpha", username="chalpha")
    ch2 = SimpleNamespace(id=-100902, title="Ch Beta", username="chbeta")
    msgs = {
        -100901: [
            _make_video_msg(10, "Heart Beat S03E01 720p WEB-DL.mkv", size=400 * 1024 * 1024),
            _make_video_msg(11, "Heart Beat S03E01 1080p WEB-DL.mkv", size=900 * 1024 * 1024),
            _make_video_msg(12, "The Court S01E01 720p.mkv", size=350 * 1024 * 1024),
        ],
        -100902: [
            _make_video_msg(20, "Heart Beat S03E01 1080p HEVC WEB-DL.mkv", size=750 * 1024 * 1024),
        ],
    }
    fake_client = _make_fake_client(
        dialogs_data=[
            SimpleNamespace(entity=ch1, name="Ch Alpha", id=-100901),
            SimpleNamespace(entity=ch2, name="Ch Beta", id=-100902),
        ],
        messages_by_chat=msgs,
    )
    emitted = []

    async def _capture_emit(event, payload, user_id):
        emitted.append((event, payload, user_id))

    with patch.object(st_route, "series_tracker", isolated), \
         patch("app.routes.series_tracker._resolve_caller_scope", new=AsyncMock(return_value=("default", fake_client))), \
         patch.object(isolated, "_emit_state_update", side_effect=_capture_emit), \
         patch("app.services.series_tracker.send_desktop_notification"), \
         patch("app.services.series_tracker.auto_send", new=AsyncMock(return_value=("fdm", True))):

        with TestClient(app) as tc:
            r_hb = tc.post(
                "/api/series-tracker/rules",
                json={"title": "Heart Beat", "last_season": 3, "last_episode": 0, "quality_wait_secs": 0, "scan_now": False},
            ).json()["rule"]
            r_ct = tc.post(
                "/api/series-tracker/rules",
                json={"title": "The Court", "last_season": 1, "last_episode": 0, "quality_wait_secs": 0, "scan_now": False},
            ).json()["rule"]

            # 1) Multi-candidate scan keeps 1 canonical row but stores all 3 variants sorted highest first
            scan1 = tc.post("/api/series-tracker/scan").json()
            assert scan1["matched"] == 2
            state1 = tc.get("/api/series-tracker/state").json()
            dets1 = {d["rule_id"]: d for d in state1["detections"]}
            hb_det = dets1[r_hb["id"]]
            ct_det = dets1[r_ct["id"]]

            assert hb_det["resolution"] == 1080
            assert "HEVC" in hb_det["quality_label"]
            assert len(hb_det["variants"]) == 3
            res_order = [(v["resolution"], v["quality_score"]) for v in hb_det["variants"]]
            assert res_order == sorted(res_order, reverse=True)
            assert len({(v["chat_id"], v["message_id"]) for v in hb_det["variants"]}) == 3

            # get_detection returns variants too
            fetched_hb = asyncio.run(isolated.get_detection(hb_det["id"]))
            assert fetched_hb is not None and len(fetched_hb["variants"]) == 3

            # 2) Rescan with a new lower-quality (480p) candidate stores variant without duplicating canonical row or changing status
            emitted.clear()
            msgs[-100902].append(_make_video_msg(21, "Heart Beat S03E01 480p HDRip.mkv", size=220 * 1024 * 1024))
            scan2 = tc.post("/api/series-tracker/scan", json={"rule_id": r_hb["id"]}).json()
            assert scan2["matched"] == 0
            hb_after_low = asyncio.run(isolated.get_detection(hb_det["id"]))
            assert hb_after_low["status"] == "detected"
            assert hb_after_low["resolution"] == 1080
            assert len(hb_after_low["variants"]) == 4
            assert any(v["resolution"] == 480 for v in hb_after_low["variants"])
            assert any(ev == "series_tracker:rules_updated" and p.get("reason") == "variants_updated" for ev, p, _ in emitted)

            # 3) Upgrade to 2160p preserves all 4 prior variants alongside the new 2160p variant
            msgs[-100901].append(_make_video_msg(13, "Heart Beat S03E01 2160p 4K WEB-DL HEVC.mkv", size=2_200 * 1024 * 1024))
            scan3 = tc.post("/api/series-tracker/scan", json={"rule_id": r_hb["id"]}).json()
            assert scan3["matched"] == 1
            hb_upg = asyncio.run(isolated.get_detection(hb_det["id"]))
            assert hb_upg["status"] == "upgraded"
            assert hb_upg["upgrade_count"] == 1
            assert hb_upg["resolution"] == 2160
            assert len(hb_upg["variants"]) == 5
            assert [v["resolution"] for v in hb_upg["variants"]][0] == 2160

            # 4) select-variant switches canonical row without touching status, detected_at, upgrade_count, updated_at, or unseen_count
            v_720 = next(v for v in hb_upg["variants"] if v["resolution"] == 720)
            ct_var_id = ct_det["variants"][0]["id"]

            assert tc.post(f"/api/series-tracker/detections/{hb_det['id']}/select-variant", json={"variant_id": "var_missing"}).status_code == 404
            assert tc.post("/api/series-tracker/detections/rel_missing/select-variant", json={"variant_id": v_720["id"]}).status_code == 404
            assert tc.post(f"/api/series-tracker/detections/{hb_det['id']}/select-variant", json={"variant_id": ct_var_id}).status_code == 404

            emitted.clear()
            before_rule = {r["id"]: r for r in tc.get("/api/series-tracker/state").json()["rules"]}[r_hb["id"]]
            sel_res = tc.post(
                f"/api/series-tracker/detections/{hb_det['id']}/select-variant",
                json={"variant_id": v_720["id"]},
            )
            assert sel_res.status_code == 200
            sel_det = sel_res.json()["detection"]
            assert sel_det["chat_id"] == v_720["chat_id"]
            assert sel_det["message_id"] == v_720["message_id"]
            assert sel_det["filename"] == v_720["filename"]
            assert sel_det["resolution"] == 720
            assert sel_det["quality_label"] == v_720["quality_label"]
            assert sel_det["stream_url"].startswith(f"/stream/{v_720['chat_id']}/{v_720['message_id']}/")
            assert sel_det["status"] == "upgraded"
            assert sel_det["detected_at"] == hb_upg["detected_at"]
            assert sel_det["updated_at"] == hb_upg["updated_at"]
            assert sel_det["upgrade_count"] == 1
            assert len(sel_det["variants"]) == 5

            after_rule = {r["id"]: r for r in tc.get("/api/series-tracker/state").json()["rules"]}[r_hb["id"]]
            assert after_rule["unseen_count"] == before_rule["unseen_count"] == 1
            assert after_rule["has_new_episodes"] is True
            assert after_rule["last_season"] == before_rule["last_season"]
            assert after_rule["last_episode"] == before_rule["last_episode"]

            assert any(
                ev == "series_tracker:rules_updated"
                and p.get("reason") == "variant_selected"
                and p.get("rule_id") == r_hb["id"]
                and p.get("detection_id") == hb_det["id"]
                and p["detection"]["message_id"] == v_720["message_id"]
                and len(p["detection"]["variants"]) == 5
                for ev, p, _ in emitted
            )

            # 5) delete_detection cleans up all variants for that detection only
            assert tc.delete(f"/api/series-tracker/detections/{hb_det['id']}").status_code == 200
            with sqlite3.connect(str(db_file)) as conn:
                hb_var_cnt = conn.execute(
                    "SELECT COUNT(*) FROM tracked_episode_variants WHERE detection_id = ?;",
                    (hb_det["id"],),
                ).fetchone()[0]
                ct_var_cnt = conn.execute(
                    "SELECT COUNT(*) FROM tracked_episode_variants WHERE detection_id = ?;",
                    (ct_det["id"],),
                ).fetchone()[0]
            assert hb_var_cnt == 0
            assert ct_var_cnt == 1

            # 6) delete_rule cleans up remaining variants for that rule
            assert tc.delete(f"/api/series-tracker/rules/{r_ct['id']}").status_code == 200
            with sqlite3.connect(str(db_file)) as conn:
                rem = conn.execute("SELECT COUNT(*) FROM tracked_episode_variants;").fetchone()[0]
            assert rem == 0


def test_legacy_releases_seeded_into_variants_table(tmp_path):
    import sqlite3

    db_file = tmp_path / "legacy_variants.db"
    with sqlite3.connect(str(db_file)) as conn:
        conn.execute(
            """
            CREATE TABLE tracked_series (
                id TEXT PRIMARY KEY,
                user_id TEXT NOT NULL DEFAULT 'default',
                title TEXT NOT NULL,
                normalized_title TEXT NOT NULL,
                aliases_json TEXT NOT NULL DEFAULT '[]',
                last_season INTEGER NOT NULL DEFAULT 0,
                last_episode INTEGER NOT NULL DEFAULT 0,
                min_quality INTEGER NOT NULL DEFAULT 0,
                preferred_quality INTEGER NOT NULL DEFAULT 0,
                quality_wait_secs INTEGER NOT NULL DEFAULT 25,
                source_channels_json TEXT NOT NULL DEFAULT '[]',
                auto_notify INTEGER NOT NULL DEFAULT 1,
                auto_download INTEGER NOT NULL DEFAULT 0,
                auto_save_me INTEGER NOT NULL DEFAULT 1,
                enabled INTEGER NOT NULL DEFAULT 1,
                last_scanned_at REAL DEFAULT 0,
                created_at REAL NOT NULL,
                updated_at REAL NOT NULL
            );
            """
        )
        conn.execute(
            """
            CREATE TABLE tracked_episode_releases (
                id TEXT PRIMARY KEY,
                rule_id TEXT NOT NULL,
                user_id TEXT NOT NULL DEFAULT 'default',
                series_title TEXT NOT NULL,
                season INTEGER NOT NULL,
                episode_start INTEGER NOT NULL,
                episode_end INTEGER NOT NULL,
                episode_label TEXT NOT NULL,
                chat_id TEXT NOT NULL,
                chat_title TEXT DEFAULT '',
                message_id INTEGER NOT NULL,
                filename TEXT NOT NULL,
                clean_name TEXT NOT NULL,
                file_size INTEGER NOT NULL DEFAULT 0,
                resolution INTEGER NOT NULL DEFAULT 0,
                quality_label TEXT NOT NULL,
                quality_score INTEGER NOT NULL DEFAULT 0,
                status TEXT NOT NULL DEFAULT 'detected',
                upgrade_count INTEGER NOT NULL DEFAULT 0,
                previous_quality_label TEXT DEFAULT NULL,
                previous_filename TEXT DEFAULT NULL,
                saved_to_me INTEGER NOT NULL DEFAULT 0,
                saved_me_message_id INTEGER DEFAULT NULL,
                auto_downloaded INTEGER NOT NULL DEFAULT 0,
                manager_used TEXT DEFAULT NULL,
                posted_at REAL NOT NULL DEFAULT 0,
                detected_at REAL NOT NULL,
                updated_at REAL NOT NULL,
                UNIQUE(rule_id, season, episode_start, episode_end)
            );
            """
        )
        conn.execute(
            "INSERT INTO tracked_series (id, title, normalized_title, created_at, updated_at) VALUES ('r1', 'Alpha', 'alpha', 100.0, 100.0);"
        )
        conn.execute(
            """
            INSERT INTO tracked_episode_releases (
                id, rule_id, series_title, season, episode_start, episode_end, episode_label,
                chat_id, chat_title, message_id, filename, clean_name, file_size, resolution,
                quality_label, quality_score, status, detected_at, updated_at
            ) VALUES ('rel_abc', 'r1', 'Alpha', 1, 1, 1, 'S01E01', '-1001', 'Alpha Ch', 42, 'a.mkv', 'a.mkv', 500, 1080, '1080p', 1080, 'detected', 200.0, 200.0);
            """
        )
        conn.commit()

    migrated = SeriesTrackerService(db_path=db_file)
    dets = asyncio.run(migrated.list_detections())
    assert len(dets) == 1
    assert len(dets[0]["variants"]) == 1
    v = dets[0]["variants"][0]
    assert v["id"] == "var_rel_abc"
    assert v["detection_id"] == "rel_abc"
    assert v["chat_id"] == "-1001"
    assert v["message_id"] == 42
    assert v["resolution"] == 1080
    # Re-initializing is idempotent
    SeriesTrackerService(db_path=db_file)
    with sqlite3.connect(str(db_file)) as conn:
        assert conn.execute("SELECT COUNT(*) FROM tracked_episode_variants;").fetchone()[0] == 1
