"""Unit tests for ShowBotDiscoveryService and link extraction."""

from __future__ import annotations

import asyncio
import sqlite3
import time
from pathlib import Path
from types import SimpleNamespace
from typing import Any, Dict, List

from telethon.tl.functions.channels import JoinChannelRequest, LeaveChannelRequest
from telethon.tl.functions.contacts import SearchRequest as ContactsSearchRequest
from telethon.tl.functions.messages import CheckChatInviteRequest, ImportChatInviteRequest
from telethon.tl.types import (
    Channel,
    DocumentAttributeFilename,
    DocumentAttributeVideo,
    MessageEntityTextUrl,
    MessageEntityUrl,
    User,
)

from app.services.show_bot_discovery import (
    ShowBotDiscoveryService,
    extract_tme_candidates,
)


def _make_video_msg(msg_id: int, filename: str, resolution_h: int = 1080, width: int = 1920) -> SimpleNamespace:
    return SimpleNamespace(
        id=msg_id,
        out=False,
        raw_text=filename,
        message=filename,
        media=True,
        video=True,
        document=SimpleNamespace(
            size=500_000_000,
            mime_type="video/mp4",
            attributes=[
                DocumentAttributeFilename(file_name=filename),
                DocumentAttributeVideo(duration=2400, w=width, h=resolution_h),
            ],
        ),
        file=SimpleNamespace(name=filename, size=500_000_000, mime_type="video/mp4"),
        buttons=None,
    )


def _make_bot_reply(msg_id: int, text: str, buttons: Any = None) -> SimpleNamespace:
    return SimpleNamespace(
        id=msg_id,
        out=False,
        raw_text=text,
        message=text,
        buttons=buttons,
    )


# minimal fake telegram client so discovery tests never touch the network
class FakeTelethonClient:
    """Minimal mock of a Telethon client for testing ShowBotDiscoveryService."""

    def __init__(
        self,
        bot_replies: Dict[str, List[SimpleNamespace]],
        entities: Dict[str, SimpleNamespace],
        chat_messages: Dict[str, List[SimpleNamespace]],
        invite_info: Dict[str, SimpleNamespace] | None = None,
        import_chats: Dict[str, SimpleNamespace] | None = None,
        dialogs: List[SimpleNamespace] | None = None,
    ):
        self.bot_replies = bot_replies
        self.entities = entities
        self.chat_messages = chat_messages
        self.invite_info = invite_info or {}
        self.import_chats = import_chats or {}
        self.dialogs = dialogs or []
        self.calls: List[tuple[str, Any]] = []
        self._next_msg_id = 1

    async def iter_dialogs(self, limit: int = 200):
        for dialog in self.dialogs[:limit]:
            yield dialog

    async def get_entity(self, ref: Any) -> SimpleNamespace:
        key = str(ref)
        if key in self.entities:
            return self.entities[key]
        return SimpleNamespace(id=hash(key) % 100000, username=key, title=key)

    async def send_message(self, peer: Any, text: str) -> SimpleNamespace:
        self.calls.append(("send_message", (getattr(peer, "username", str(peer)), text)))
        mid = self._next_msg_id
        self._next_msg_id += 1
        return SimpleNamespace(id=mid, out=True, message=text)

    async def iter_messages(self, peer: Any, limit: int = 40, min_id: int = 0):
        key = str(getattr(peer, "username", None) or getattr(peer, "title", None) or getattr(peer, "id", peer))
        if key in self.bot_replies:
            for msg in self.bot_replies[key]:
                if getattr(msg, "id", 0) > min_id:
                    yield msg
            return
        if key in self.chat_messages:
            for msg in self.chat_messages[key][:limit]:
                yield msg

    async def __call__(self, request: Any) -> Any:
        if isinstance(request, CheckChatInviteRequest):
            self.calls.append(("CheckChatInviteRequest", request.hash))
            return self.invite_info.get(
                request.hash,
                SimpleNamespace(request_needed=False, title=f"Invite {request.hash}"),
            )
        if isinstance(request, ImportChatInviteRequest):
            self.calls.append(("ImportChatInviteRequest", request.hash))
            chat = self.import_chats.get(
                request.hash,
                SimpleNamespace(id=999, title=f"Private {request.hash}", username=None),
            )
            return SimpleNamespace(chats=[chat])
        if isinstance(request, JoinChannelRequest):
            self.calls.append(("JoinChannelRequest", getattr(request.channel, "username", getattr(request.channel, "title", ""))))
            return SimpleNamespace(chats=[request.channel])
        if isinstance(request, LeaveChannelRequest):
            self.calls.append(("LeaveChannelRequest", getattr(request.channel, "title", getattr(request.channel, "username", ""))))
            return SimpleNamespace()
        raise AssertionError(f"Unexpected request: {request!r}")


def _create_episodes_table(db_path: Path) -> None:
    with sqlite3.connect(str(db_path)) as conn:
        conn.execute(
            """
            CREATE TABLE IF NOT EXISTS tracked_episode_releases (
                id TEXT PRIMARY KEY,
                rule_id TEXT NOT NULL,
                user_id TEXT NOT NULL DEFAULT 'default',
                posted_at REAL DEFAULT 0,
                detected_at REAL DEFAULT 0
            );
            """
        )
        conn.commit()


def test_extract_tme_candidates_plain_and_buttons():
    text = (
        "Check @SomeShowChannel and https://t.me/AnotherShow_HD/123 "
        "or private https://t.me/+AbC_123-xyz and t.me/joinchat/OldHash99 "
        "skip https://t.me/share/url"
    )
    buttons = [
        [SimpleNamespace(url="https://t.me/BtnShowChan")],
        [{"url": "https://t.me/+BtnPrivateHash"}],
        [SimpleNamespace(url="https://t.me/SomeShowChannel")],
    ]
    cands = extract_tme_candidates(text, buttons=buttons, source_bot="finder_bot")
    pairs = [(c.kind, c.value) for c in cands]

    assert ("private_invite", "AbC_123-xyz") in pairs
    assert ("private_invite", "OldHash99") in pairs
    assert ("private_invite", "BtnPrivateHash") in pairs
    assert ("public_username", "anothershow_hd") in pairs
    assert ("public_username", "someshowchannel") in pairs
    assert ("public_username", "btnshowchan") in pairs
    assert all(v != "share" for _, v in pairs)
    assert len(pairs) == len(set(pairs))


def test_skips_request_needed_private_invite(tmp_path: Path):
    svc = ShowBotDiscoveryService(db_path=tmp_path / "test.db", delay_scale=0.0)
    rule = {"id": "r1", "title": "Severance", "aliases": [], "preferred_quality": 1080}

    async def _run():
        await svc.update_config(user_id="default", bot_ids=["finder_bot"])
        client = FakeTelethonClient(
            bot_replies={
                "finder_bot": [_make_bot_reply(10, "https://t.me/+ReqHash1")],
            },
            entities={"finder_bot": SimpleNamespace(id=1, username="finder_bot", bot=True)},
            chat_messages={},
            invite_info={"ReqHash1": SimpleNamespace(request_needed=True, title="Approval Only")},
        )
        res = await svc.discover_for_rule(rule, client, reply_wait_secs=0.01)
        return res, client

    res, client = asyncio.run(_run())
    assert res["status"] == "completed"
    assert res["joined_count"] == 0
    assert ("CheckChatInviteRequest", "ReqHash1") in client.calls
    assert not any(name == "ImportChatInviteRequest" for name, _ in client.calls)
    assert any(log["action"] == "skipped_request_needed" for log in res["logs"])


def test_public_chat_inspected_before_join(tmp_path: Path):
    svc = ShowBotDiscoveryService(db_path=tmp_path / "test.db", delay_scale=0.0)
    rule = {"id": "r2", "title": "Severance", "aliases": [], "preferred_quality": 1080}

    async def _run():
        await svc.update_config(user_id="default", bot_ids=["finder_bot"])
        client = FakeTelethonClient(
            bot_replies={
                "finder_bot": [_make_bot_reply(10, "t.me/NoMatchPub t.me/GoodMatchPub")],
            },
            entities={
                "finder_bot": SimpleNamespace(id=1, username="finder_bot", bot=True),
                "nomatchpub": SimpleNamespace(id=20, username="nomatchpub", title="No Match Pub"),
                "goodmatchpub": SimpleNamespace(id=21, username="goodmatchpub", title="Good Match Pub"),
            },
            chat_messages={
                "nomatchpub": [_make_video_msg(1, "Other.Show.S01E01.1080p.mkv")],
                "goodmatchpub": [_make_video_msg(2, "Severance.S02E01.720p.mkv", resolution_h=720, width=1280)],
            },
        )
        res = await svc.discover_for_rule(rule, client, reply_wait_secs=0.01)
        return res, client

    res, client = asyncio.run(_run())
    joined = [arg for name, arg in client.calls if name == "JoinChannelRequest"]
    assert joined == ["goodmatchpub"]
    assert "nomatchpub" not in joined
    assert res["joined_count"] == 1
    assert res["best_resolution"] == 720
    assert res["met_target_quality"] is False


def test_private_invite_joined_inspected_and_left_on_no_match(tmp_path: Path):
    svc = ShowBotDiscoveryService(db_path=tmp_path / "test.db", delay_scale=0.0)
    rule = {"id": "r3", "title": "Severance", "aliases": [], "preferred_quality": 1080}

    async def _run():
        await svc.update_config(user_id="default", bot_ids=["finder_bot"])
        priv_chat = SimpleNamespace(id=300, title="Empty Private Chat", username=None)
        client = FakeTelethonClient(
            bot_replies={
                "finder_bot": [_make_bot_reply(10, "https://t.me/+PrivNoMatch")],
            },
            entities={"finder_bot": SimpleNamespace(id=1, username="finder_bot", bot=True)},
            chat_messages={
                "Empty Private Chat": [_make_video_msg(1, "Random.Movie.2024.1080p.mp4")],
            },
            invite_info={"PrivNoMatch": SimpleNamespace(request_needed=False, title="Empty Private Chat")},
            import_chats={"PrivNoMatch": priv_chat},
        )
        res = await svc.discover_for_rule(rule, client, reply_wait_secs=0.01)
        return res, client

    res, client = asyncio.run(_run())
    assert ("CheckChatInviteRequest", "PrivNoMatch") in client.calls
    assert ("ImportChatInviteRequest", "PrivNoMatch") in client.calls
    assert ("LeaveChannelRequest", "Empty Private Chat") in client.calls
    assert res["joined_count"] == 0
    assert any(log["action"] == "left_no_match" for log in res["logs"])


def test_stops_when_target_quality_met(tmp_path: Path):
    svc = ShowBotDiscoveryService(db_path=tmp_path / "test.db", delay_scale=0.0)
    rule = {"id": "r4", "title": "Severance", "aliases": []}

    async def _run():
        await svc.update_config(user_id="default", bot_ids=["finder_bot"])
        client = FakeTelethonClient(
            bot_replies={
                "finder_bot": [_make_bot_reply(10, "t.me/Chan1080 t.me/ChanExtra")],
            },
            entities={
                "finder_bot": SimpleNamespace(id=1, username="finder_bot", bot=True),
                "chan1080": SimpleNamespace(id=41, username="chan1080", title="Chan 1080"),
                "chanextra": SimpleNamespace(id=42, username="chanextra", title="Chan Extra"),
            },
            chat_messages={
                "chan1080": [_make_video_msg(1, "Severance.S02E01.1080p.WEB-DL.mkv", resolution_h=1080)],
                "chanextra": [_make_video_msg(2, "Severance.S02E02.2160p.WEB-DL.mkv", resolution_h=2160, width=3840)],
            },
        )
        res = await svc.discover_for_rule(rule, client, reply_wait_secs=0.01)
        return res, client

    res, client = asyncio.run(_run())
    joined = [arg for name, arg in client.calls if name == "JoinChannelRequest"]
    assert joined == ["chan1080"]
    assert res["met_target_quality"] is True
    assert res["best_resolution"] == 1080
    assert "target_quality_met" in res["last_reason"]


# cap joins at 3 matching chats so we dont spam telegram or hit floodwaits
def test_stops_when_three_matching_chats_joined(tmp_path: Path):
    svc = ShowBotDiscoveryService(db_path=tmp_path / "test.db", delay_scale=0.0)
    rule = {"id": "r5", "title": "Severance", "aliases": [], "preferred_quality": 1080}

    async def _run():
        await svc.update_config(user_id="default", bot_ids=["finder_bot"])
        client = FakeTelethonClient(
            bot_replies={
                "finder_bot": [_make_bot_reply(10, "t.me/PubOne t.me/PubTwo t.me/PubThree t.me/PubFour")],
            },
            entities={
                "finder_bot": SimpleNamespace(id=1, username="finder_bot", bot=True),
                "pubone": SimpleNamespace(id=51, username="pubone", title="Pub One"),
                "pubtwo": SimpleNamespace(id=52, username="pubtwo", title="Pub Two"),
                "pubthree": SimpleNamespace(id=53, username="pubthree", title="Pub Three"),
                "pubfour": SimpleNamespace(id=54, username="pubfour", title="Pub Four"),
            },
            chat_messages={
                "pubone": [_make_video_msg(1, "Severance.S02E01.720p.mkv", resolution_h=720, width=1280)],
                "pubtwo": [_make_video_msg(2, "Severance.S02E02.720p.mkv", resolution_h=720, width=1280)],
                "pubthree": [_make_video_msg(3, "Severance.S02E03.720p.mkv", resolution_h=720, width=1280)],
                "pubfour": [_make_video_msg(4, "Severance.S02E04.1080p.mkv", resolution_h=1080, width=1920)],
            },
        )
        res = await svc.discover_for_rule(rule, client, reply_wait_secs=0.01)
        return res, client

    res, client = asyncio.run(_run())
    joined = [arg for name, arg in client.calls if name == "JoinChannelRequest"]
    assert joined == ["pubone", "pubtwo", "pubthree"]
    assert res["joined_count"] == 3
    assert "max_joined_reached" in res["last_reason"]


# re-run discovery once the cached result ages past the 5 day ttl
def test_stale_rediscovery_triggers_after_5_days(tmp_path: Path):
    db_path = tmp_path / "test.db"
    _create_episodes_table(db_path)
    svc = ShowBotDiscoveryService(db_path=db_path, delay_scale=0.0)

    now = time.time()
    six_days_ago = now - (6 * 86400)
    two_days_ago = now - (2 * 86400)

    with sqlite3.connect(str(db_path)) as conn:
        conn.execute(
            "INSERT INTO tracked_episode_releases (id, rule_id, user_id, posted_at, detected_at) VALUES (?, ?, ?, ?, ?);",
            ("ep1", "stale_rule", "default", six_days_ago, six_days_ago),
        )
        conn.execute(
            "INSERT INTO tracked_episode_releases (id, rule_id, user_id, posted_at, detected_at) VALUES (?, ?, ?, ?, ?);",
            ("ep2", "fresh_rule", "default", two_days_ago, two_days_ago),
        )
        conn.commit()

    rules = [
        {"id": "stale_rule", "title": "Stale Show", "enabled": True, "created_at": six_days_ago},
        {"id": "fresh_rule", "title": "Fresh Show", "enabled": True, "created_at": six_days_ago},
    ]

    async def _run():
        await svc.update_config(user_id="default", bot_ids=["finder_bot"], stale_days=5)
        client = FakeTelethonClient(
            bot_replies={"finder_bot": []},
            entities={"finder_bot": SimpleNamespace(id=1, username="finder_bot", bot=True)},
            chat_messages={},
        )
        results = await svc.check_and_rediscover_stale(rules, client, user_id="default", now=now)
        return results, client

    results, client = asyncio.run(_run())
    assert [r["rule_id"] for r in results] == ["stale_rule"]
    sent_texts = [arg[1] for name, arg in client.calls if name == "send_message"]
    assert sent_texts == ["Stale Show"]


def _make_dialog(
    chat_id: int,
    name: str,
    username: str | None = None,
    *,
    bot: bool = True,
    deleted: bool = False,
    blocked: bool = False,
) -> SimpleNamespace:
    entity = SimpleNamespace(
        id=chat_id,
        username=username,
        first_name=name,
        bot=bot,
        deleted=deleted,
        blocked=blocked,
        scam=False,
        fake=False,
    )
    return SimpleNamespace(id=chat_id, name=name, title=name, entity=entity, blocked=blocked)


def test_auto_configure_search_bots_matches_name_and_username_case_insensitive(tmp_path: Path):
    svc = ShowBotDiscoveryService(db_path=tmp_path / "test.db", delay_scale=0.0)
    dialogs = [
        _make_dialog(101, "Movie Search Bot", "movie_finder_bot"),
        _make_dialog(102, "Quick Finder", "tvSEARCH_bot"),
        _make_dialog(103, "Deleted Search Bot", "del_search_bot", deleted=True),
        _make_dialog(104, "Blocked Bot", "blocked_search_bot", blocked=True),
        _make_dialog(105, "Search Channel", "search_chan", bot=False),
        _make_dialog(106, "Weather Bot", "weather_bot"),
    ]
    client = FakeTelethonClient(bot_replies={}, entities={}, chat_messages={}, dialogs=dialogs)

    async def _run():
        bots = await svc.list_bot_dialogs(client)
        cfg = await svc.auto_configure_search_bots(client, user_id="default")
        return bots, cfg

    bots, cfg = asyncio.run(_run())
    assert [b["id"] for b in bots] == ["101", "102", "106"]
    assert {b["id"]: b["is_search_bot"] for b in bots} == {
        "101": True,
        "102": True,
        "106": False,
    }
    assert cfg["bot_ids"] == ["101", "102"]
    assert cfg["bots_configured"] is False


def test_auto_configure_respects_manual_config_and_explicit_empty(tmp_path: Path):
    svc = ShowBotDiscoveryService(db_path=tmp_path / "test.db", delay_scale=0.0)
    dialogs = [
        _make_dialog(201, "Auto Search Bot", "auto_search_bot"),
    ]
    client = FakeTelethonClient(bot_replies={}, entities={}, chat_messages={}, dialogs=dialogs)

    async def _run():
        await svc.update_config(user_id="u_manual", bot_ids=["manual_bot"])
        cfg_manual = await svc.auto_configure_search_bots(client, user_id="u_manual")

        await svc.update_config(user_id="u_empty", bot_ids=[])
        cfg_empty = await svc.auto_configure_search_bots(client, user_id="u_empty")
        disc_empty = await svc.discover_for_rule(
            {"id": "r_empty", "title": "Severance", "aliases": []},
            client,
            user_id="u_empty",
            reply_wait_secs=0.01,
        )
        return cfg_manual, cfg_empty, disc_empty

    cfg_manual, cfg_empty, disc_empty = asyncio.run(_run())
    assert cfg_manual["bot_ids"] == ["manual_bot"]
    assert cfg_manual["bots_configured"] is True

    assert cfg_empty["bot_ids"] == []
    assert cfg_empty["bots_configured"] is True
    assert disc_empty["status"] == "skipped"
    assert "manual" in (disc_empty["last_error"] or "").lower()


def test_discover_for_rule_auto_configures_on_fresh_setup(tmp_path: Path):
    svc = ShowBotDiscoveryService(db_path=tmp_path / "test.db", delay_scale=0.0)
    rule = {"id": "r_auto", "title": "Severance", "aliases": [], "preferred_quality": 1080}

    dialogs = [
        _make_dialog(301, "QuickSearchBot", "quick_search_bot"),
        _make_dialog(302, "Random Bot", "random_helper_bot"),
    ]
    client = FakeTelethonClient(
        bot_replies={
            "quick_search_bot": [_make_bot_reply(10, "t.me/FoundShowPub")],
        },
        entities={
            "301": SimpleNamespace(id=301, username="quick_search_bot", bot=True),
            "foundshowpub": SimpleNamespace(id=401, username="foundshowpub", title="Found Show Pub"),
        },
        chat_messages={
            "foundshowpub": [_make_video_msg(1, "Severance.S02E01.1080p.WEB-DL.mkv", resolution_h=1080)],
        },
        dialogs=dialogs,
    )

    async def _run():
        res = await svc.discover_for_rule(rule, client, user_id="default", reply_wait_secs=0.01)
        cfg = await svc.get_config(user_id="default")
        return res, cfg

    res, cfg = asyncio.run(_run())
    assert cfg["bot_ids"] == ["301"]
    assert cfg["bots_configured"] is False
    assert res["status"] == "completed"
    assert res["joined_count"] == 1
    assert any(log["action"] == "auto_configured_bots" for log in res["logs"])


def test_discover_for_rule_graceful_when_no_search_bots_match(tmp_path: Path):
    svc = ShowBotDiscoveryService(db_path=tmp_path / "test.db", delay_scale=0.0)
    rule = {"id": "r_none", "title": "Severance", "aliases": []}
    client = FakeTelethonClient(
        bot_replies={},
        entities={},
        chat_messages={},
        dialogs=[_make_dialog(401, "Weather Bot", "weather_bot")],
    )

    res = asyncio.run(svc.discover_for_rule(rule, client, user_id="default", reply_wait_secs=0.01))
    assert res["status"] == "skipped"
    assert "no matching 'search' bots" in (res["last_error"] or "").lower()


def test_extract_tme_candidates_entities_text_url_and_url():
    text = "Click here for episodes or check t.me/DirectEntityChan"
    entities = [
        MessageEntityTextUrl(offset=6, length=4, url="https://t.me/HiddenShowChan"),
        MessageEntityTextUrl(offset=15, length=8, url="https://t.me/+HiddenPrivHash"),
        MessageEntityUrl(offset=33, length=21),
    ]
    cands = extract_tme_candidates(text, entities=entities, source_bot="entity_bot")
    pairs = [(c.kind, c.value) for c in cands]

    assert ("public_username", "hiddenshowchan") in pairs
    assert ("private_invite", "HiddenPrivHash") in pairs
    assert ("public_username", "directentitychan") in pairs


def test_filters_self_bot_and_non_channel_entities(tmp_path: Path):
    svc = ShowBotDiscoveryService(db_path=tmp_path / "test.db", delay_scale=0.0)
    rule = {"id": "r_self", "title": "The Office", "aliases": [], "preferred_quality": 1080}

    async def _run():
        await svc.update_config(user_id="default", bot_ids=["7106415730"])
        client = FakeTelethonClient(
            bot_replies={
                "CinemaHubLKBot": [
                    _make_bot_reply(
                        10,
                        "https://t.me/CinemaHubLKBot https://t.me/SomeUserAcct https://t.me/ValidShowChan",
                    )
                ],
            },
            entities={
                "7106415730": SimpleNamespace(id=7106415730, username="CinemaHubLKBot", bot=True),
                "cinemahublkbot": SimpleNamespace(id=7106415730, username="CinemaHubLKBot", bot=True),
                "someuseracct": SimpleNamespace(id=888, username="SomeUserAcct", first_name="Alice", bot=False),
                "validshowchan": SimpleNamespace(
                    id=999,
                    username="ValidShowChan",
                    title="Valid Show Chan",
                    broadcast=True,
                    megagroup=False,
                    bot=False,
                ),
            },
            chat_messages={
                "ValidShowChan": [_make_video_msg(1, "The.Office.S01E01.1080p.mkv", resolution_h=1080)],
            },
        )
        res = await svc.discover_for_rule(rule, client, reply_wait_secs=0.01)
        return res, client

    res, client = asyncio.run(_run())
    joined = [arg for name, arg in client.calls if name == "JoinChannelRequest"]
    assert joined == ["ValidShowChan"]
    assert any(log["action"] == "skipped_not_channel" and "someuseracct" in log["candidate"].lower() for log in res["logs"])
    assert not any("cinemahublkbot" in (log["candidate"] or "").lower() for log in res["logs"])


def test_skipped_run_does_not_stamp_last_discovered_at(tmp_path: Path):
    svc = ShowBotDiscoveryService(db_path=tmp_path / "test.db", delay_scale=0.0)
    rule = {"id": "r_skip_ts", "title": "Severance", "aliases": []}

    async def _run():
        # client is None
        res1 = await svc.discover_for_rule(rule, client=None, user_id="default")
        # empty bot_ids
        await svc.update_config(user_id="default", bot_ids=[])
        client = FakeTelethonClient(bot_replies={}, entities={}, chat_messages={})
        res2 = await svc.discover_for_rule(rule, client=client, user_id="default", reply_wait_secs=0.01)
        undisc = await svc.get_undiscovered_rules([rule], user_id="default")
        return res1, res2, undisc

    res1, res2, undisc = asyncio.run(_run())
    assert res1["status"] == "skipped"
    assert res1["last_discovered_at"] == 0.0
    assert res2["status"] == "skipped"
    assert res2["last_discovered_at"] == 0.0
    assert [r["id"] for r in undisc] == ["r_skip_ts"]


def test_collect_bot_replies_waits_past_placeholder_for_final_message(tmp_path: Path):
    svc = ShowBotDiscoveryService(db_path=tmp_path / "test.db", delay_scale=0.0)

    class PlaceholderThenResultClient:
        def __init__(self):
            self.poll_count = 0

        async def iter_messages(self, peer: Any, limit: int = 15, min_id: int = 0):
            self.poll_count += 1
            if self.poll_count <= 2:
                yield _make_bot_reply(2, "Searching... please wait")
            else:
                yield _make_bot_reply(2, "Found: https://t.me/RealResultChan")

    client = PlaceholderThenResultClient()
    replies = asyncio.run(
        svc._collect_bot_replies(
            client,
            SimpleNamespace(username="slow_bot"),
            sent_msg_id=1,
            wait_secs=0.25,
            poll_interval=0.02,
        )
    )
    assert client.poll_count >= 3
    assert any("RealResultChan" in (r.raw_text or "") for r in replies)


def test_learns_and_persists_command_hint_for_bot(tmp_path: Path):
    svc = ShowBotDiscoveryService(db_path=tmp_path / "test.db", delay_scale=0.0)
    rule = {"id": "r_cmd", "title": "Severance", "aliases": [], "preferred_quality": 1080}

    class CommandHintClient(FakeTelethonClient):
        async def send_message(self, peer: Any, text: str) -> SimpleNamespace:
            self.calls.append(("send_message", (getattr(peer, "username", str(peer)), text)))
            mid = self._next_msg_id
            self._next_msg_id += 1
            if text.startswith("/search "):
                self.bot_replies["cmd_bot"] = [_make_bot_reply(mid + 1, "https://t.me/CmdFoundChan")]
            else:
                self.bot_replies["cmd_bot"] = [_make_bot_reply(mid + 1, "Usage: please send /search <movie or series name>")]
            return SimpleNamespace(id=mid, out=True, message=text)

    async def _run():
        await svc.update_config(user_id="default", bot_ids=["cmd_bot"])
        client = CommandHintClient(
            bot_replies={},
            entities={
                "cmd_bot": SimpleNamespace(id=50, username="cmd_bot", bot=True),
                "cmdfoundchan": SimpleNamespace(id=51, username="cmdfoundchan", title="Cmd Found Chan", broadcast=True),
            },
            chat_messages={
                "cmdfoundchan": [_make_video_msg(1, "Severance.S02E01.1080p.mkv", resolution_h=1080)],
            },
        )
        res1 = await svc.discover_for_rule(rule, client, reply_wait_secs=0.01)
        learned = await svc.get_bot_search_method("default", "cmd_bot")

        # Second run should immediately use the learned /search command without plain probe.
        client.calls.clear()
        rule2 = {"id": "r_cmd2", "title": "Fallout", "aliases": [], "preferred_quality": 1080}
        await svc.discover_for_rule(rule2, client, reply_wait_secs=0.01)
        sent_second = [arg[1] for name, arg in client.calls if name == "send_message"]
        return res1, learned, sent_second

    res1, learned, sent_second = asyncio.run(_run())
    assert learned == "cmd:/search"
    assert res1["joined_count"] == 1
    assert any(log["action"] == "bot_method_learned" for log in res1["logs"])
    assert sent_second == ["/search Fallout"]


def test_direct_file_reply_and_inline_query_fallback(tmp_path: Path):
    svc = ShowBotDiscoveryService(db_path=tmp_path / "test.db", delay_scale=0.0)

    # 1. Direct matching file reply inside bot chat
    rule_direct = {"id": "r_direct", "title": "Severance", "aliases": [], "preferred_quality": 1080}
    client_direct = FakeTelethonClient(
        bot_replies={
            "file_bot": [_make_video_msg(10, "Severance.S02E01.1080p.WEB-DL.mkv", resolution_h=1080)],
        },
        entities={"file_bot": SimpleNamespace(id=60, username="file_bot", bot=True)},
        chat_messages={},
    )

    # 2. Inline query fallback when plain reply yields no links/files
    class InlineFallbackClient(FakeTelethonClient):
        async def inline_query(self, peer: Any, query: str):
            self.calls.append(("inline_query", (getattr(peer, "username", str(peer)), query)))
            return [
                SimpleNamespace(
                    title="Severance HD",
                    description="https://t.me/InlineFoundChan",
                    url=None,
                    message=None,
                    buttons=None,
                    document=None,
                    video=None,
                )
            ]

    rule_inline = {"id": "r_inline", "title": "Severance", "aliases": [], "preferred_quality": 1080}
    client_inline = InlineFallbackClient(
        bot_replies={"inline_bot": []},
        entities={
            "inline_bot": SimpleNamespace(id=61, username="inline_bot", bot=True, inline_placeholder="Search..."),
            "inlinefoundchan": SimpleNamespace(id=62, username="inlinefoundchan", title="Inline Found Chan", broadcast=True),
        },
        chat_messages={
            "inlinefoundchan": [_make_video_msg(1, "Severance.S02E02.1080p.mkv", resolution_h=1080)],
        },
    )

    async def _run():
        await svc.update_config(user_id="u_direct", bot_ids=["file_bot"])
        res_direct = await svc.discover_for_rule(rule_direct, client_direct, user_id="u_direct", reply_wait_secs=0.01)

        await svc.update_config(user_id="u_inline", bot_ids=["inline_bot"])
        res_inline = await svc.discover_for_rule(rule_inline, client_inline, user_id="u_inline", reply_wait_secs=0.01)
        inline_method = await svc.get_bot_search_method("u_inline", "inline_bot")
        return res_direct, res_inline, inline_method

    res_direct, res_inline, inline_method = asyncio.run(_run())
    assert any(log["action"] == "direct_file_hit" for log in res_direct["logs"])
    assert not any(log["action"] == "bot_no_links" for log in res_direct["logs"])
    assert res_direct["best_resolution"] == 1080
    assert res_direct["met_target_quality"] is True

    assert inline_method == "inline"
    assert res_inline["joined_count"] == 1
    assert any(name == "inline_query" for name, _ in client_inline.calls)


def test_chat_name_reply_resolved_via_global_search(tmp_path: Path):
    svc = ShowBotDiscoveryService(db_path=tmp_path / "test.db", delay_scale=0.0)
    rule = {"id": "r_name", "title": "Severance", "aliases": [], "preferred_quality": 1080}

    class GlobalSearchClient(FakeTelethonClient):
        async def __call__(self, request: Any) -> Any:
            if isinstance(request, ContactsSearchRequest):
                self.calls.append(("ContactsSearchRequest", request.q))
                if "severance" in request.q.lower():
                    return SimpleNamespace(
                        chats=[
                            SimpleNamespace(id=701, username="some_bot", first_name="Severance Bot", bot=True),
                            SimpleNamespace(
                                id=702,
                                username="severance_hd_hub",
                                title="Severance HD Hub",
                                broadcast=True,
                                megagroup=False,
                                bot=False,
                            ),
                        ]
                    )
                return SimpleNamespace(chats=[])
            return await super().__call__(request)

    async def _run():
        await svc.update_config(user_id="default", bot_ids=["name_bot"])
        client = GlobalSearchClient(
            bot_replies={
                "name_bot": [
                    _make_bot_reply(
                        10,
                        "Join\nNext\nPage 1/2\nChannel: Severance HD Hub",
                    )
                ],
            },
            entities={"name_bot": SimpleNamespace(id=70, username="name_bot", bot=True)},
            chat_messages={
                "severance_hd_hub": [_make_video_msg(1, "Severance.S02E03.1080p.WEB-DL.mkv", resolution_h=1080)],
            },
        )
        res = await svc.discover_for_rule(rule, client, reply_wait_secs=0.01)
        return res, client

    res, client = asyncio.run(_run())
    search_queries = [arg for name, arg in client.calls if name == "ContactsSearchRequest"]
    joined = [arg for name, arg in client.calls if name == "JoinChannelRequest"]
    assert search_queries == ["Severance HD Hub"]
    assert joined == ["severance_hd_hub"]
    assert res["joined_count"] == 1
    assert res["best_resolution"] == 1080
    assert any(log["action"] == "bot_chat_names_extracted" for log in res["logs"])


def test_infer_bot_search_method_from_history_cmd_find(tmp_path: Path):
    svc = ShowBotDiscoveryService(db_path=tmp_path / "test.db", delay_scale=0.0)
    rule = {"id": "r_hist", "title": "Severance", "aliases": [], "preferred_quality": 1080}

    class HistoryBotClient(FakeTelethonClient):
        def __init__(self, *args, history: List[SimpleNamespace], **kwargs):
            super().__init__(*args, **kwargs)
            self.history = history
            self.history_calls = 0

        async def get_messages(self, peer: Any, limit: int = 30):
            self.history_calls += 1
            return self.history[:limit]

        async def send_message(self, peer: Any, text: str) -> SimpleNamespace:
            self.calls.append(("send_message", (getattr(peer, "username", str(peer)), text)))
            mid = self._next_msg_id
            self._next_msg_id += 1
            if text.startswith("/find "):
                self.bot_replies["hist_bot"] = [_make_bot_reply(mid + 1, "https://t.me/HistFoundChan")]
            else:
                self.bot_replies["hist_bot"] = []
            return SimpleNamespace(id=mid, out=True, message=text)

    history = [
        SimpleNamespace(id=1, out=True, raw_text="/start", message="/start", buttons=None),
        SimpleNamespace(id=2, out=True, raw_text="/help", message="/help", buttons=None),
        SimpleNamespace(id=3, out=True, raw_text="/find Avatar", message="/find Avatar", buttons=None),
        SimpleNamespace(id=4, out=False, raw_text="Found https://t.me/AvatarChan", message="Found https://t.me/AvatarChan", buttons=None),
        SimpleNamespace(id=5, out=True, raw_text="/find Inception", message="/find Inception", buttons=None),
        SimpleNamespace(id=6, out=False, raw_text="Found https://t.me/InceptionChan", message="Found https://t.me/InceptionChan", buttons=None),
    ]

    async def _run():
        await svc.update_config(user_id="default", bot_ids=["hist_bot"])
        client = HistoryBotClient(
            bot_replies={},
            entities={
                "hist_bot": SimpleNamespace(id=80, username="hist_bot", bot=True),
                "histfoundchan": SimpleNamespace(id=81, username="histfoundchan", title="Hist Found Chan", broadcast=True),
            },
            chat_messages={
                "histfoundchan": [_make_video_msg(1, "Severance.S02E01.1080p.WEB-DL.mkv", resolution_h=1080)],
            },
            history=history,
        )
        res = await svc.discover_for_rule(rule, client, reply_wait_secs=0.01)
        learned = await svc.get_bot_search_method("default", "hist_bot")
        return res, client, learned

    res, client, learned = asyncio.run(_run())
    sent_texts = [arg[1] for name, arg in client.calls if name == "send_message"]
    assert learned == "cmd:/find"
    assert sent_texts == ["/find Severance"]
    assert client.history_calls == 1
    assert res["joined_count"] == 1
    assert any(log["action"] == "bot_method_inferred" for log in res["logs"])
