"""Isolated unit tests for DB models/repositories, metadata, manager detection, and session migration."""

from __future__ import annotations

import datetime
import json
import sys
import types
import uuid
from pathlib import Path
from unittest.mock import AsyncMock, MagicMock, patch

import httpx
import pytest
import pytest_asyncio
from sqlalchemy import Column, String, select
from sqlalchemy.dialects.postgresql import UUID as PG_UUID
from sqlalchemy.ext.asyncio import AsyncSession, async_sessionmaker, create_async_engine
from sqlalchemy.orm import DeclarativeBase
from telethon.crypto import AuthKey
from telethon.sessions import SQLiteSession, StringSession

import app.db.session  # noqa: F401 - registers SQLite compiler hooks for PG_UUID if any
from app.db.base import Base
from app.db.models.audit import AuditEvent
from app.db.models.history import CinemaVideosCache, UploadHistory
from app.db.models.user import AppUser
from app.db.repositories.audit_repo import AuditRepository
from app.db.repositories.base_repo import BaseRepository
from app.services import manager_detector, show_metadata
from app.telegram import session_migration
from app.telegram.session_migration import LegacySessionMigrator


class _OwnerModel(Base):
    __tablename__ = "_test_owner_records"
    __table_args__ = {"extend_existing": True}

    id = Column(PG_UUID(as_uuid=True), primary_key=True, default=uuid.uuid4)
    owner_user_id = Column(PG_UUID(as_uuid=True), nullable=False)
    name = Column(String(64), nullable=False)


class _NoTenantBase(DeclarativeBase):
    pass


class _NoTenantModel(_NoTenantBase):
    __tablename__ = "_test_no_tenant"

    id = Column(PG_UUID(as_uuid=True), primary_key=True, default=uuid.uuid4)
    label = Column(String(32), nullable=False)


@pytest_asyncio.fixture
async def db_session(tmp_path: Path):
    db_file = tmp_path / "unit_db.sqlite3"
    engine = create_async_engine(f"sqlite+aiosqlite:///{db_file}", echo=False)
    async with engine.begin() as conn:
        await conn.run_sync(Base.metadata.create_all)
        await conn.run_sync(_NoTenantBase.metadata.create_all)

    session_factory = async_sessionmaker(engine, expire_on_commit=False, class_=AsyncSession)
    async with session_factory() as session:
        yield session

    await engine.dispose()


# ---------------------------------------------------------------------------
# AuditEvent & UploadHistory / CinemaVideosCache models
# ---------------------------------------------------------------------------


def test_audit_event_model_schema():
    assert AuditEvent.__tablename__ == "audit_events"
    index_names = {idx.name for idx in AuditEvent.__table__.indexes}
    assert "idx_audit_user_created" in index_names
    assert "idx_audit_event_created" in index_names
    cols = AuditEvent.__table__.columns
    assert cols["event_type"].nullable is False
    assert cols["user_id"].nullable is True
    assert cols["metadata_json"].nullable is True


@pytest.mark.asyncio
async def test_audit_event_and_history_models_persist(db_session: AsyncSession):
    user = AppUser(id=uuid.uuid4(), role="user", display_name="ModelTester", status="active")
    db_session.add(user)
    await db_session.flush()

    ev = AuditEvent(
        id=uuid.uuid4(),
        user_id=user.id,
        event_type="unit.test",
        ip_address="127.0.0.1",
        user_agent="pytest",
        metadata_json='{"ok": true}',
    )
    up = UploadHistory(
        id="up_1",
        filename="movie.mkv",
        file_size=1024,
        chat_id="-100123",
        status="completed",
        created_at="2026-01-01T00:00:00Z",
    )
    cache = CinemaVideosCache(
        chat_id="-100123",
        videos_json="[]",
        video_count=0,
        updated_at=1234.5,
    )
    db_session.add_all([ev, up, cache])
    await db_session.commit()

    got_ev = (await db_session.execute(select(AuditEvent).where(AuditEvent.id == ev.id))).scalar_one()
    assert got_ev.created_at is not None
    assert got_ev.event_type == "unit.test"

    got_up = (await db_session.execute(select(UploadHistory).where(UploadHistory.id == "up_1"))).scalar_one()
    assert got_up.user_id == "default"
    assert got_up.parts_count == 1

    got_cache = (
        await db_session.execute(
            select(CinemaVideosCache).where(CinemaVideosCache.chat_id == "-100123")
        )
    ).scalar_one()
    assert got_cache.user_id == "default"
    assert got_cache.account_id == "default"


def test_history_model_indexes():
    assert UploadHistory.__tablename__ == "upload_history"
    idx_names = {idx.name for idx in UploadHistory.__table__.indexes}
    assert "idx_history_created" in idx_names
    assert "idx_history_user_created" in idx_names
    pk_cols = [c.name for c in CinemaVideosCache.__table__.primary_key.columns]
    assert pk_cols == ["user_id", "account_id", "chat_id"]


# ---------------------------------------------------------------------------
# BaseRepository & AuditRepository
# ---------------------------------------------------------------------------


@pytest.mark.asyncio
async def test_base_repo_owner_user_id_scoping_and_delete(db_session: AsyncSession):
    u1, u2 = uuid.uuid4(), uuid.uuid4()
    r1 = _OwnerModel(id=uuid.uuid4(), owner_user_id=u1, name="mine")
    r2 = _OwnerModel(id=uuid.uuid4(), owner_user_id=u2, name="theirs")
    db_session.add_all([r1, r2])
    await db_session.commit()

    repo = BaseRepository(_OwnerModel, db_session)
    assert (await repo.get_by_id(r1.id)).name == "mine"
    assert await repo.get_by_id(uuid.uuid4()) is None

    assert (await repo.get_scoped(r1.id, u1)).name == "mine"
    assert await repo.get_scoped(r1.id, u2) is None

    listed = await repo.list_by_owner(u1)
    assert [x.id for x in listed] == [r1.id]

    assert await repo.delete_scoped(r1.id, u2) is False
    assert await repo.delete_scoped(r1.id, u1) is True
    assert await repo.get_by_id(r1.id) is None


@pytest.mark.asyncio
async def test_base_repo_user_id_scoping_and_missing_column(db_session: AsyncSession):
    u1, u2 = uuid.uuid4(), uuid.uuid4()
    db_session.add_all([
        AppUser(id=u1, role="user", display_name="u1", status="active"),
        AppUser(id=u2, role="user", display_name="u2", status="active"),
    ])
    await db_session.flush()

    ev1 = AuditEvent(id=uuid.uuid4(), user_id=u1, event_type="a")
    ev2 = AuditEvent(id=uuid.uuid4(), user_id=u2, event_type="b")
    db_session.add_all([ev1, ev2])
    await db_session.commit()

    audit_base = BaseRepository(AuditEvent, db_session)
    assert (await audit_base.get_scoped(ev1.id, u1)).id == ev1.id
    assert await audit_base.get_scoped(ev1.id, u2) is None
    assert [x.id for x in await audit_base.list_by_owner(u1)] == [ev1.id]
    assert await audit_base.delete_scoped(ev1.id, u1) is True

    no_tenant_repo = BaseRepository(_NoTenantModel, db_session)
    with pytest.raises(AttributeError, match="no tenant ownership column"):
        await no_tenant_repo.get_scoped(uuid.uuid4(), u1)
    with pytest.raises(AttributeError, match="no tenant ownership column"):
        await no_tenant_repo.list_by_owner(u1)


@pytest.mark.asyncio
async def test_audit_repo_log_event_sanitizes_sensitive_metadata(db_session: AsyncSession):
    user = AppUser(id=uuid.uuid4(), role="admin", display_name="admin", status="active")
    db_session.add(user)
    await db_session.flush()

    repo = AuditRepository(db_session)
    tg_id = uuid.uuid4()
    event = await repo.log_event(
        event_type="auth.login",
        user_id=user.id,
        telegram_account_id=tg_id,
        ip_address="10.0.0.1",
        user_agent="TestAgent/1.0",
        metadata={
            "action": "login",
            "session_string": "secret-session",
            "accessToken": "secret-token",
            "user_password": "secret-password",
            "api_Key": "secret-key",
            "attempts": 1,
        },
    )
    assert event.event_type == "auth.login"
    assert event.telegram_account_id == tg_id
    parsed = json.loads(event.metadata_json)
    assert parsed == {"action": "login", "attempts": 1}

    event_no_meta = await repo.log_event(event_type="auth.logout", user_id=user.id, metadata=None)
    assert event_no_meta.metadata_json is None


# ---------------------------------------------------------------------------
# show_metadata service
# ---------------------------------------------------------------------------


def test_show_metadata_helpers_and_episode_stats():
    assert show_metadata._strip_html("<p>Hello&nbsp;<b>World</b>!</p>") == "Hello World !"
    assert show_metadata._strip_html("") is None
    assert show_metadata._strip_html("   <br/>  ") is None
    assert show_metadata._normalize_query("  The   Boys  ") == "the boys"

    assert show_metadata._extract_episode_stats([]) == (None, None, None)

    today = datetime.date.today().isoformat()
    future = (datetime.date.today() + datetime.timedelta(days=30)).isoformat()
    eps = [
        {"season": 1, "number": 1, "airdate": "2020-01-01"},
        {"season": 2, "number": 5, "airdate": today},
        {"season": 3, "number": 1, "airdate": future},
        "invalid",
    ]
    assert show_metadata._extract_episode_stats(eps) == (3, 2, 5)

    # Fallback when no past airdate is populated
    future_only = [
        {"season": 1, "number": 2, "airdate": ""},
        {"season": 2, "number": 4, "airdate": future},
    ]
    assert show_metadata._extract_episode_stats(future_only) == (2, 2, 4)

    # Non-positive episode numbers
    assert show_metadata._extract_episode_stats([{"season": 1, "number": 0, "airdate": ""}]) == (1, None, None)


def test_show_metadata_parse_queries_profile_and_year_mismatch():
    payload = {
        "id": 99,
        "name": "Dark Matter",
        "image": {"medium": "https://img/med.jpg", "original": "https://img/orig.jpg"},
        "summary": "<p>Sci-fi &amp; thriller.</p>",
        "status": "Running",
        "language": "English",
        "genres": ["Drama", "Sci-Fi", ""],
        "webChannel": {"name": "Apple TV+"},
        "premiered": "2024-05-08",
        "url": "https://www.tvmaze.com/shows/99/dark-matter",
        "externals": {"imdb": "tt19231492"},
        "_embedded": {"episodes": [{"season": 1, "number": 9, "airdate": "2024-06-26"}]},
    }
    parsed = show_metadata._parse_tvmaze_show(payload)
    assert parsed["title"] == "Dark Matter"
    assert parsed["poster_url"] == "https://img/orig.jpg"
    assert parsed["overview"] == "Sci-fi & thriller."
    assert parsed["network"] == "Apple TV+"
    assert parsed["year"] == "2024"
    assert parsed["imdb_id"] == "tt19231492"
    assert parsed["web_seasons"] == 1
    assert parsed["web_latest_episode"] == 9
    assert parsed["source"] == "tvmaze"

    assert show_metadata.build_show_search_queries({}) == []
    queries = show_metadata.build_show_search_queries(
        {
            "title": "Dark Matter",
            "language": "English",
            "last_season": 2,
            "aliases": ["DM 2024", "Dark Matter", "Alt Name"],
        },
        max_queries=4,
    )
    assert queries == ["Dark Matter", "Dark Matter English", "Dark Matter S02", "DM 2024"]

    profile = show_metadata.build_file_match_profile(
        {
            "title": "Dark Matter",
            "aliases": ["DM"],
            "premiered": "2024-05-08",
            "web_seasons": 1,
            "web_latest_season": 1,
            "ended_seasons": [1, 1],
            "web_status": "Ended",
        }
    )
    assert profile["year"] == 2024
    assert profile["title_tokens"] == ["dark", "matter"]
    assert profile["ended_seasons"] == [1]

    # Single-season ended show flags >=2 year drift
    assert show_metadata.has_year_mismatch("Dark.Matter.2015.S01E01.mkv", profile) == 2015
    assert show_metadata.has_year_mismatch("Dark.Matter.2024.S01E01.mkv", profile) is None
    assert show_metadata.has_year_mismatch("Dark.Matter.S01E01.mkv", profile) is None

    # Running / multi-season show permits years up to current_year + 1
    running_profile = dict(profile, web_status="Running", max_season=3)
    assert show_metadata.has_year_mismatch(f"Dark.Matter.{datetime.date.today().year}.S03E01.mkv", running_profile) is None
    assert show_metadata.has_year_mismatch("Dark.Matter.2019.S01E01.mkv", running_profile) == 2019

    # Year appearing inside title/alias is allowed
    year_in_title = dict(profile, title="Blade Runner 2049", year=2017)
    assert show_metadata.has_year_mismatch("Blade.Runner.2049.2017.mkv", year_in_title) is None


@pytest.mark.asyncio
async def test_lookup_show_metadata_caching_and_errors():
    show_metadata.clear_metadata_cache()
    assert await show_metadata.lookup_show_metadata("a") is None

    mock_resp = MagicMock()
    mock_resp.status_code = 200
    mock_resp.json.return_value = {"id": 1, "name": "Severance", "premiered": "2022-02-18"}

    mock_client = AsyncMock()
    mock_client.get.return_value = mock_resp
    mock_cm = AsyncMock()
    mock_cm.__aenter__.return_value = mock_client
    mock_cm.__aexit__.return_value = False

    with patch.object(show_metadata.httpx, "AsyncClient", return_value=mock_cm):
        first = await show_metadata.lookup_show_metadata("Severance")
        second = await show_metadata.lookup_show_metadata("  severance ")
    assert first["title"] == "Severance"
    assert second["title"] == "Severance"
    assert mock_client.get.await_count == 1

    # 404 is cached as a miss
    show_metadata.clear_metadata_cache()
    resp_404 = MagicMock(status_code=404)
    mock_client.get.reset_mock()
    mock_client.get.return_value = resp_404
    with patch.object(show_metadata.httpx, "AsyncClient", return_value=mock_cm):
        assert await show_metadata.lookup_show_metadata("UnknownShowXYZ") is None
        assert await show_metadata.lookup_show_metadata("unknownshowxyz") is None
    assert mock_client.get.await_count == 1

    # 500 and network errors return None without caching
    show_metadata.clear_metadata_cache()
    resp_500 = MagicMock(status_code=500)
    mock_client.get.reset_mock()
    mock_client.get.return_value = resp_500
    with patch.object(show_metadata.httpx, "AsyncClient", return_value=mock_cm):
        assert await show_metadata.lookup_show_metadata("TempErrShow") is None
    assert "temperrshow" not in show_metadata._cache

    mock_client.get.side_effect = httpx.ConnectError("boom")
    with patch.object(show_metadata.httpx, "AsyncClient", return_value=mock_cm):
        assert await show_metadata.lookup_show_metadata("NetErrShow") is None
    assert "neterrshow" not in show_metadata._cache

    # Cache pruning drops expired entries
    show_metadata.clear_metadata_cache()
    now = 1000.0
    for i in range(show_metadata._CACHE_MAX_ENTRIES):
        show_metadata._cache[f"k{i}"] = (now - 10 if i == 0 else now + 100 + i, None)
    show_metadata._prune_cache(now)
    assert "k0" not in show_metadata._cache
    show_metadata.clear_metadata_cache()


# ---------------------------------------------------------------------------
# manager_detector service
# ---------------------------------------------------------------------------


def test_detect_managers_linux_and_windows():
    flatpak_ok = MagicMock(returncode=0)
    with patch.object(manager_detector.sys, "platform", "linux"), \
         patch.object(manager_detector.subprocess, "run", return_value=flatpak_ok), \
         patch.object(manager_detector.shutil, "which", side_effect=lambda b: "/usr/bin/aria2c" if b == "aria2c" else None), \
         patch.object(manager_detector.os.path, "isfile", return_value=False):
        found = manager_detector.detect_managers()
    assert found == {"fdm": "flatpak", "aria2": "/usr/bin/aria2c"}

    with patch.object(manager_detector.sys, "platform", "win32"), \
         patch.object(manager_detector.shutil, "which", side_effect=lambda e: r"C:\bin\aria2c.exe" if e == "aria2c.exe" else None), \
         patch.object(manager_detector.os.path, "isfile", side_effect=lambda p: p.endswith("IDMan.exe")):
        win_found = manager_detector.detect_managers()
    assert win_found["aria2"] == r"C:\bin\aria2c.exe"
    assert win_found["idm"].endswith("IDMan.exe")


def test_is_manager_running_variants():
    fake_proc = MagicMock()
    fake_proc.info = {"name": "aria2c", "cmdline": ["/usr/bin/aria2c"]}
    fake_psutil = types.SimpleNamespace(
        NoSuchProcess=RuntimeError,
        AccessDenied=PermissionError,
        ZombieProcess=OSError,
        process_iter=lambda attrs: [fake_proc],
    )
    with patch.object(manager_detector.sys, "platform", "linux"), \
         patch.dict(sys.modules, {"psutil": fake_psutil}):
        assert manager_detector.is_manager_running("aria2") is True
        assert manager_detector.is_manager_running("kget") is False

    # Windows tasklist branch
    win_res = MagicMock(stdout="IDMan.exe   1234 Console   1  10,000 K\n")
    with patch.object(manager_detector.sys, "platform", "win32"), \
         patch.object(manager_detector.subprocess, "run", return_value=win_res):
        assert manager_detector.is_manager_running("idm") is True
        assert manager_detector.is_manager_running("unknown") is False


def test_get_desktop_env_windows_and_linux():
    with patch.object(manager_detector.sys, "platform", "win32"), \
         patch.dict(manager_detector.os.environ, {"TEST_ENV_KEY": "ok"}, clear=False):
        env = manager_detector.get_desktop_env()
    assert env["TEST_ENV_KEY"] == "ok"

    with patch.object(manager_detector.sys, "platform", "linux"), \
         patch.object(manager_detector.subprocess, "check_output", return_value="DISPLAY=:2\nWAYLAND_DISPLAY=wayland-1\n"), \
         patch.dict(manager_detector.os.environ, {}, clear=True):
        env = manager_detector.get_desktop_env()
    assert env["DISPLAY"] == ":2"
    assert env["WAYLAND_DISPLAY"] == "wayland-1"
    assert env["XDG_RUNTIME_DIR"].startswith("/run/user/")


@pytest.mark.asyncio
async def test_ensure_trigger_and_auto_send_manager():
    assert await manager_detector.ensure_manager_running("aria2", {}) is True
    assert await manager_detector.ensure_manager_running("direct", {}) is True

    with patch.object(manager_detector, "is_manager_running", side_effect=[False, True]), \
         patch.object(manager_detector, "_get_desktop_env", return_value={"DISPLAY": ":0"}), \
         patch.object(manager_detector.subprocess, "Popen") as mock_popen, \
         patch.object(manager_detector.asyncio, "sleep", new_callable=AsyncMock):
        ok = await manager_detector.ensure_manager_running("fdm", {"fdm": "flatpak"})
    assert ok is True
    mock_popen.assert_called_once()

    # Missing manager returns False
    assert await manager_detector.trigger_manager("kget", "https://example.com/f", installed={}) is False

    # aria2 launch on Linux
    with patch.object(manager_detector.sys, "platform", "linux"), \
         patch.object(manager_detector, "_get_desktop_env", return_value={}), \
         patch.object(manager_detector.subprocess, "Popen") as mock_popen:
        ok = await manager_detector.trigger_manager("aria2", "https://example.com/f.mkv", installed={"aria2": "/usr/bin/aria2c"})
    assert ok is True
    assert mock_popen.call_args[0][0][0] == "aria2c"

    # auto_send prefers preferred manager, then priority order, then direct
    with patch.object(manager_detector, "detect_managers", return_value={"fdm": "/usr/bin/fdm", "aria2": "/usr/bin/aria2c"}), \
         patch.object(manager_detector, "trigger_manager", new_callable=AsyncMock, return_value=True) as mock_trig:
        mgr, ok = await manager_detector.auto_send("https://example.com/f", preferred="aria2")
    assert (mgr, ok) == ("aria2", True)
    mock_trig.assert_awaited_once()

    with patch.object(manager_detector, "detect_managers", return_value={}):
        assert await manager_detector.auto_send("https://example.com/f") == ("direct", False)


# ---------------------------------------------------------------------------
# LegacySessionMigrator
# ---------------------------------------------------------------------------


def _create_telethon_sqlite_session(path_without_ext: Path, with_auth_key: bool = True) -> str:
    s = SQLiteSession(str(path_without_ext))
    s.set_dc(2, "149.154.167.51", 443)
    expected = ""
    if with_auth_key:
        key = AuthKey(bytes(range(256)))
        s.auth_key = key
        ss = StringSession()
        ss.set_dc(2, "149.154.167.51", 443)
        ss.auth_key = key
        expected = ss.save()
    s.save()
    s.close()
    return expected


def test_inspect_and_extract_legacy_sessions(tmp_path: Path, monkeypatch):
    primary_base = tmp_path / "primary"
    sec_base = tmp_path / "secondary"
    expected_str = _create_telethon_sqlite_session(primary_base, with_auth_key=True)
    rust_db = tmp_path / "rust_session_123.db"
    rust_db.write_bytes(b"sqlite")

    monkeypatch.setattr(session_migration, "DATA_DIR", tmp_path)
    monkeypatch.setattr(session_migration, "SESSION_FILE_PATH", primary_base.with_suffix(".session"))
    monkeypatch.setattr(session_migration, "SESSION_FILE_PATH_2", sec_base.with_suffix(".session"))

    report = LegacySessionMigrator.inspect_legacy_sessions()
    assert report["primary_telethon"]["exists"] is True
    assert report["primary_telethon"]["has_auth_key"] is True
    assert report["primary_telethon"]["dc_id"] == 2
    assert report["secondary_telethon"]["exists"] is False
    assert len(report["rust_sessions"]) == 1

    extracted = LegacySessionMigrator.extract_telethon_string_session(primary_base.with_suffix(".session"))
    assert extracted == expected_str
    assert LegacySessionMigrator.extract_telethon_string_session(sec_base.with_suffix(".session")) is None

    # Empty auth key returns None
    empty_base = tmp_path / "empty"
    _create_telethon_sqlite_session(empty_base, with_auth_key=False)
    assert LegacySessionMigrator.extract_telethon_string_session(empty_base.with_suffix(".session")) is None


def test_extract_telethon_string_session_sqlite_fallback(tmp_path: Path):
    base = tmp_path / "locked"
    expected = _create_telethon_sqlite_session(base, with_auth_key=True)
    session_file = base.with_suffix(".session")

    with patch.object(session_migration, "SQLiteSession", side_effect=RuntimeError("database is locked")):
        assert LegacySessionMigrator.extract_telethon_string_session(session_file) == expected


@pytest.mark.asyncio
async def test_migrator_migrate_dry_run_full_and_rollback(db_session: AsyncSession, tmp_path: Path, monkeypatch):
    primary_base = tmp_path / "mig_primary"
    sec_base = tmp_path / "mig_sec"
    _create_telethon_sqlite_session(primary_base, with_auth_key=True)
    _create_telethon_sqlite_session(sec_base, with_auth_key=True)

    monkeypatch.setattr(session_migration, "SESSION_FILE_PATH", primary_base.with_suffix(".session"))
    monkeypatch.setattr(session_migration, "SESSION_FILE_PATH_2", sec_base.with_suffix(".session"))

    migrator = LegacySessionMigrator(db_session)

    # Non-existent owner user
    res_missing_user = await migrator.migrate(uuid.uuid4(), primary_telegram_user_id=111)
    assert res_missing_user.success is False
    assert "does not exist" in res_missing_user.errors[0]

    owner = AppUser(id=uuid.uuid4(), role="admin", display_name="owner", status="active")
    db_session.add(owner)
    await db_session.commit()

    # Dry run does not mutate DB
    dry = await migrator.migrate(owner.id, primary_telegram_user_id=111, dry_run=True)
    assert dry.success is True
    assert dry.dry_run is True
    assert any("Dry run completed" in n for n in dry.notes)

    # Full migrate with mocked vault round-trip (avoids requiring master key env setup)
    vault_store: dict[tuple[uuid.UUID, uuid.UUID], str] = {}

    async def fake_save(owner_user_id, account_id, plaintext_session):
        vault_store[(owner_user_id, account_id)] = plaintext_session
        return 1

    async def fake_load(owner_user_id, account_id):
        return vault_store.get((owner_user_id, account_id))

    async def fake_delete(owner_user_id, account_id):
        vault_store.pop((owner_user_id, account_id), None)

    migrator.vault_repo.save_session = AsyncMock(side_effect=fake_save)
    migrator.vault_repo.load_session = AsyncMock(side_effect=fake_load)
    migrator.vault_repo.delete_session = AsyncMock(side_effect=fake_delete)

    res = await migrator.migrate(
        owner_user_id=owner.id,
        primary_telegram_user_id=111,
        secondary_telegram_user_id=222,
        dry_run=False,
    )
    assert res.success is True
    assert len(res.migrated_accounts) == 2
    assert {a["role"] for a in res.migrated_accounts} == {"primary", "turbo"}

    # Rollback deletes accounts and vault records
    assert await migrator.rollback(owner.id) is True
    assert vault_store == {}
