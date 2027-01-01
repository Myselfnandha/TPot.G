import asyncio
import sys
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import AsyncMock

import pytest
from fastapi.testclient import TestClient

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))

from app.main import app
from app.models import UploadStatus
from app.services.queue_manager import QueueManager, UploadItem
from app.services.uploader import UploadFailedError


@pytest.fixture
def authorized_upload_client(monkeypatch):
    monkeypatch.setattr("app.routes.upload._get_verified_principal", lambda req: None)
    monkeypatch.setattr(
        "app.routes.upload.TelegramClientManager.is_authorized",
        AsyncMock(return_value=True),
    )
    return TestClient(app)


def test_direct_upload_preserves_task_id_and_enqueues_non_null_id(
    authorized_upload_client, tmp_path, monkeypatch
):
    monkeypatch.setattr("app.routes.upload.TEMP_UPLOAD_DIR", tmp_path)
    enqueued_items = []

    async def _fake_add_task(item, scheduled_at=None):
        enqueued_items.append(item)
        return item.id

    monkeypatch.setattr("app.routes.upload.queue_manager.add_task", _fake_add_task)

    resp = authorized_upload_client.post(
        "/api/upload",
        files={"file": ("sadie-sink.3840x2160.mp4", b"video-bytes-1234", "video/mp4")},
        data={"chat_id": "me", "upload_id": "mp4-task-123"},
    )
    assert resp.status_code == 200
    body = resp.json()
    assert body["task_id"] == "mp4-task-123"
    assert len(enqueued_items) == 1
    assert enqueued_items[0].id == "mp4-task-123"
    assert enqueued_items[0].file_size == len(b"video-bytes-1234")


def test_direct_and_chunk_upload_reject_empty_zero_byte_files(
    authorized_upload_client, tmp_path, monkeypatch
):
    monkeypatch.setattr("app.routes.upload.TEMP_UPLOAD_DIR", tmp_path)

    resp_direct = authorized_upload_client.post(
        "/api/upload",
        files={"file": ("empty_folder", b"", "application/octet-stream")},
        data={"chat_id": "me", "upload_id": "empty-direct-1"},
    )
    assert resp_direct.status_code == 400
    assert "empty" in resp_direct.json()["detail"].lower()

    resp_chunk = authorized_upload_client.post(
        "/api/upload/chunk",
        files={"file": ("blob", b"", "application/octet-stream")},
        data={
            "upload_id": "empty-chunk-1",
            "chunk_index": 0,
            "total_chunks": 1,
            "offset": 0,
            "total_size": 0,
            "filename": "empty_folder",
        },
    )
    assert resp_chunk.status_code == 400
    assert "empty" in resp_chunk.json()["detail"].lower()


@pytest.mark.asyncio
async def test_queue_manager_rejects_zero_byte_file(tmp_path):
    empty_file = tmp_path / "empty.bin"
    empty_file.write_bytes(b"")

    qm = QueueManager(max_concurrent=1)
    item = UploadItem(
        task_id="zero-1",
        file_path=empty_file,
        original_filename="empty.bin",
        chat_id="me",
        is_temp_file=False,
    )
    fake_client = SimpleNamespace(is_user_authorized=AsyncMock(return_value=True))

    with pytest.raises(UploadFailedError, match="empty"):
        await qm._process_upload(item, client=fake_client)


@pytest.mark.asyncio
async def test_queue_manager_emits_progress_and_speed_for_fast_single_mp4(tmp_path, monkeypatch):
    mp4_file = tmp_path / "sadie-sink.3840x2160.mp4"
    mp4_file.write_bytes(b"x" * 1024)

    events = []

    def _capture(item: UploadItem):
        events.append(
            (
                item.status,
                item.progress,
                item.uploaded_bytes,
                item.speed,
                item.current_part,
                item.total_parts,
            )
        )

    qm = QueueManager(max_concurrent=1)
    qm.set_callbacks(progress_emitter=_capture)
    item = UploadItem(
        task_id="mp4-fast-1",
        file_path=mp4_file,
        original_filename="sadie-sink.3840x2160.mp4",
        chat_id="me",
        is_temp_file=False,
    )
    fake_client = SimpleNamespace(is_user_authorized=AsyncMock(return_value=True))

    async def _fake_send_file(**kwargs):
        cb = kwargs["progress_callback"]
        await asyncio.sleep(0.02)
        cb(512, 1024)
        cb(1024, 1024)
        return SimpleNamespace(id=101)

    monkeypatch.setattr("app.services.queue_manager.send_file_to_telegram", _fake_send_file)

    await qm._process_upload(item, client=fake_client)

    uploading_events = [e for e in events if e[0] == UploadStatus.UPLOADING]
    assert any(e[1] == 50.0 and e[2] == 512 and e[3] > 0 for e in uploading_events)
    assert events[-1][0] == UploadStatus.COMPLETED
    assert events[-1][1] == 100.0


@pytest.mark.asyncio
async def test_queue_manager_resets_split_progress_and_tracks_multipart_upload(tmp_path, monkeypatch):
    mkv_file = tmp_path / "odyssey.mkv"
    mkv_file.write_bytes(b"a" * 250)

    monkeypatch.setattr("app.services.queue_manager.SPLIT_THRESHOLD", 100)
    monkeypatch.setattr("app.services.queue_manager.TelegramClientManager._cached_me", {"is_premium": False})

    events = []

    def _capture(item: UploadItem):
        events.append(
            (
                item.status,
                item.progress,
                item.uploaded_bytes,
                item.speed,
                item.current_part,
                item.total_parts,
            )
        )

    qm = QueueManager(max_concurrent=1)
    qm.set_callbacks(progress_emitter=_capture)
    item = UploadItem(
        task_id="mkv-split-1",
        file_path=mkv_file,
        original_filename="odyssey.mkv",
        chat_id="me",
        is_temp_file=False,
    )
    fake_client = SimpleNamespace(is_user_authorized=AsyncMock(return_value=True))

    async def _fake_send_file(**kwargs):
        cb = kwargs["progress_callback"]
        slice_len = kwargs["byte_length"]
        await asyncio.sleep(0.02)
        cb(slice_len // 2, slice_len)
        cb(slice_len, slice_len)
        return SimpleNamespace(id=200 + item.current_part)

    monkeypatch.setattr("app.services.queue_manager.send_file_to_telegram", _fake_send_file)

    await qm._process_upload(item, client=fake_client)

    splitting_idx = next(i for i, e in enumerate(events) if e[0] == UploadStatus.SPLITTING)
    assert events[splitting_idx][1] == 100.0
    assert events[splitting_idx][5] == 3

    first_uploading = events[splitting_idx + 1]
    assert first_uploading[0] == UploadStatus.UPLOADING
    assert first_uploading[1] == 0.0
    assert first_uploading[2] == 0

    uploading_events = [e for e in events if e[0] == UploadStatus.UPLOADING]
    assert any(e[4] == 1 and 0.0 < e[1] < 45.0 for e in uploading_events)
    assert any(e[4] == 2 and 40.0 <= e[1] <= 80.0 for e in uploading_events)
    assert any(e[4] == 3 and e[1] >= 80.0 for e in uploading_events)
    assert events[-1][0] == UploadStatus.COMPLETED
    assert events[-1][1] == 100.0


def test_caption_template_expansion_and_per_item_options(tmp_path):
    f1 = tmp_path / "movie.mp4"
    f1.write_bytes(b"abc")
    item = UploadItem(
        task_id="opt-1",
        file_path=f1,
        original_filename="movie.mp4",
        chat_id=-100123456,
        chat_name="Movies",
        caption="File: {filename} (#{index}) on {date}",
        send_as="document",
        silent=True,
        auto_split=False,
        queue_index=3,
    )
    assert "File: movie.mp4 (#3) on " in item.caption
    assert "{filename}" not in item.caption
    assert "{index}" not in item.caption
    assert "{date}" not in item.caption
    assert item.silent is True
    assert item.auto_split is False
    assert item.send_as == "document"
    assert item.chat_id == -100123456
    assert item.chat_name == "Movies"


@pytest.mark.asyncio
async def test_never_marks_completed_without_telegram_confirmation(tmp_path, monkeypatch):
    f = tmp_path / "unconfirmed.mp4"
    f.write_bytes(b"12345")

    qm = QueueManager(max_concurrent=1)
    item = UploadItem(
        task_id="unconf-1",
        file_path=f,
        original_filename="unconfirmed.mp4",
        chat_id="me",
        is_temp_file=False,
    )
    fake_client = SimpleNamespace(is_user_authorized=AsyncMock(return_value=True))

    async def _fake_send_none(**kwargs):
        kwargs["progress_callback"](5, 5)
        return None

    monkeypatch.setattr("app.services.queue_manager.send_file_to_telegram", _fake_send_none)

    with pytest.raises(UploadFailedError, match="confirm"):
        await qm._process_upload(item, client=fake_client)
    assert item.status != UploadStatus.COMPLETED


# retrying one failed upload part shouldnt reset progress for parts already accepted
@pytest.mark.asyncio
async def test_retrying_state_and_partial_part_retry(tmp_path, monkeypatch):
    f = tmp_path / "large.mkv"
    f.write_bytes(b"z" * 250)

    monkeypatch.setattr("app.services.queue_manager.SPLIT_THRESHOLD", 100)
    monkeypatch.setattr("app.services.queue_manager.TelegramClientManager._cached_me", {"is_premium": False})

    events = []

    def _capture(it: UploadItem):
        events.append((it.status, it.current_part, it.part_progress, it.progress, it.error_message))

    qm = QueueManager(max_concurrent=1)
    qm.set_callbacks(progress_emitter=_capture)
    item = UploadItem(
        task_id="retry-parts-1",
        file_path=f,
        original_filename="large.mkv",
        chat_id="me",
        is_temp_file=False,
    )
    await qm.add_task(item)
    fake_client = SimpleNamespace(is_user_authorized=AsyncMock(return_value=True))

    called_parts = []

    async def _fail_on_part2(**kwargs):
        called_parts.append(item.current_part)
        kwargs["status_callback"]("retrying", "Retrying (1/3): transient")
        kwargs["status_callback"]("uploading", None)
        if item.current_part == 2:
            raise UploadFailedError("Part 2 failed")
        slice_len = kwargs["byte_length"]
        kwargs["progress_callback"](slice_len, slice_len)
        return SimpleNamespace(id=300 + item.current_part)

    monkeypatch.setattr("app.services.queue_manager.send_file_to_telegram", _fail_on_part2)

    with pytest.raises(UploadFailedError, match="Part 2 failed"):
        await qm._process_upload(item, client=fake_client)

    assert any(e[0] == UploadStatus.RETRYING for e in events)
    assert item.completed_part_indices == {1}
    assert item.message_ids == [301]
    assert called_parts == [1, 2]

    item.status = UploadStatus.FAILED
    assert qm.retry_task("retry-parts-1") is True
    assert item.status == UploadStatus.QUEUED

    called_parts_retry = []

    async def _succeed_remaining(**kwargs):
        called_parts_retry.append(item.current_part)
        slice_len = kwargs["byte_length"]
        kwargs["progress_callback"](slice_len, slice_len)
        return SimpleNamespace(id=300 + item.current_part)

    monkeypatch.setattr("app.services.queue_manager.send_file_to_telegram", _succeed_remaining)
    await qm._process_upload(item, client=fake_client)

    assert called_parts_retry == [2, 3]
    assert item.completed_part_indices == {1, 2, 3}
    assert item.message_ids == [301, 302, 303]
    assert item.status == UploadStatus.COMPLETED


@pytest.mark.asyncio
async def test_destination_unavailable_pauses_task_with_reason(tmp_path, monkeypatch):
    from app.services.uploader import UploadDestinationUnavailableError

    f = tmp_path / "dest.mp4"
    f.write_bytes(b"data")

    qm = QueueManager(max_concurrent=1)
    item = UploadItem(
        task_id="dest-pause-1",
        file_path=f,
        original_filename="dest.mp4",
        chat_id=-100999,
        is_temp_file=False,
    )
    fake_client = SimpleNamespace(is_user_authorized=AsyncMock(return_value=True))

    async def _fake_dest_unavail(**kwargs):
        raise UploadDestinationUnavailableError("Destination chat '-100999' is unavailable: Peer not found")

    monkeypatch.setattr("app.services.queue_manager.send_file_to_telegram", _fake_dest_unavail)
    monkeypatch.setattr(qm, "_resolve_client_for_item", AsyncMock(return_value=fake_client))

    qm.start_workers()
    try:
        await qm.add_task(item)
        await asyncio.wait_for(qm.queue.join(), timeout=2.0)
        assert item.status == UploadStatus.PAUSED
        assert "unavailable" in (item.error_message or "").lower()
        assert not item.pause_event.is_set()
    finally:
        await qm.stop_workers()


# concurrent upload updates need reconciliation to agree on final state
def test_concurrency_and_reconciliation_endpoints(authorized_upload_client, tmp_path, monkeypatch):
    from app.routes.upload import queue_manager as global_qm
    from app.socket_handlers import _item_to_state_dict

    monkeypatch.setattr("app.routes.upload._get_verified_principal", lambda req: None)
    monkeypatch.setattr("app.auth.verify_admin_auth", lambda: None)

    res = authorized_upload_client.get("/api/settings/concurrency")
    assert res.status_code == 200
    assert "max_concurrent" in res.json()

    f = tmp_path / "recon.mp4"
    f.write_bytes(b"1234567890")
    item = UploadItem(
        task_id="recon-1",
        file_path=f,
        original_filename="recon.mp4",
        chat_id="me",
        chat_name="Saved Messages",
        caption="Hello {filename}",
        send_as="media",
        silent=True,
        is_temp_file=False,
    )
    item.uploaded_bytes = 5
    item.progress = 50.0
    item.part_uploaded_bytes = 5
    item.part_total_bytes = 10
    item.part_progress = 50.0
    global_qm.tasks[item.id] = item
    try:
        tasks_res = authorized_upload_client.get("/api/tasks")
        assert tasks_res.status_code == 200
        row = next(r for r in tasks_res.json() if r["id"] == "recon-1")
        for key in (
            "task_id",
            "total_bytes",
            "uploaded_bytes",
            "part_progress",
            "part_uploaded_bytes",
            "part_total_bytes",
            "current_part",
            "total_parts",
            "status",
            "silent",
            "send_as",
            "caption",
        ):
            assert key in row
        assert row["total_bytes"] == 10
        assert row["uploaded_bytes"] == 5
        assert row["part_progress"] == 50.0
        assert row["silent"] is True

        snap = _item_to_state_dict(item)
        assert snap["task_id"] == "recon-1"
        assert snap["total_bytes"] == 10
        assert snap["part_progress"] == 50.0
        assert snap["silent"] is True
    finally:
        global_qm.tasks.pop(item.id, None)


def test_batch_clear_and_delete_task_emit_snapshot(authorized_upload_client, tmp_path, monkeypatch):
    from app.routes.upload import queue_manager as global_qm

    snapshots = []

    async def _fake_emit_scoped(event, data, user_id=None):
        if event == "queue:snapshot":
            snapshots.append((event, data, user_id))

    monkeypatch.setattr("app.socket_handlers.emit_scoped_event", _fake_emit_scoped)

    f = tmp_path / "done.mp4"
    f.write_bytes(b"123")
    t_done = UploadItem("clear-1", f, "done.mp4", "me", is_temp_file=False)
    t_done.status = UploadStatus.COMPLETED
    t_canceled = UploadItem("clear-2", f, "canceled.mp4", "me", is_temp_file=False)
    t_canceled.status = UploadStatus.CANCELLED
    t_active = UploadItem("keep-3", f, "active.mp4", "me", is_temp_file=False)
    t_active.status = UploadStatus.QUEUED

    global_qm.tasks["clear-1"] = t_done
    global_qm.tasks["clear-2"] = t_canceled
    global_qm.tasks["keep-3"] = t_active
    try:
        res_clear = authorized_upload_client.post("/api/upload/batch/clear")
        assert res_clear.status_code == 200
        assert res_clear.json()["count"] == 2
        assert "clear-1" not in global_qm.tasks
        assert "clear-2" not in global_qm.tasks
        assert "keep-3" in global_qm.tasks
        assert len(snapshots) >= 1

        res_del = authorized_upload_client.delete("/api/tasks/keep-3")
        assert res_del.status_code == 200
        assert "keep-3" not in global_qm.tasks
        assert t_active.cancel_event.is_set()
    finally:
        for tid in ("clear-1", "clear-2", "keep-3"):
            global_qm.tasks.pop(tid, None)


@pytest.mark.asyncio
async def test_set_max_concurrent_one_strictly_serializes_uploads(tmp_path, monkeypatch):
    f1 = tmp_path / "a.mp4"
    f2 = tmp_path / "b.mp4"
    f1.write_bytes(b"1234")
    f2.write_bytes(b"5678")

    qm = QueueManager(max_concurrent=2)
    fake_client = SimpleNamespace(is_user_authorized=AsyncMock(return_value=True))
    monkeypatch.setattr(qm, "_resolve_client_for_item", AsyncMock(return_value=fake_client))

    active_now = 0
    max_observed = 0

    async def _slow_send(**kwargs):
        nonlocal active_now, max_observed
        active_now += 1
        max_observed = max(max_observed, active_now)
        await asyncio.sleep(0.05)
        kwargs["progress_callback"](4, 4)
        active_now -= 1
        return SimpleNamespace(id=999)

    monkeypatch.setattr("app.services.queue_manager.send_file_to_telegram", _slow_send)

    qm.start_workers()
    try:
        await asyncio.sleep(0.01)
        qm.set_max_concurrent(1)
        await qm.add_task(UploadItem("s-1", f1, "a.mp4", "me", is_temp_file=False))
        await qm.add_task(UploadItem("s-2", f2, "b.mp4", "me", is_temp_file=False))
        await asyncio.wait_for(qm.queue.join(), timeout=2.0)
        assert max_observed == 1
    finally:
        await qm.stop_workers()


@pytest.mark.asyncio
async def test_send_file_to_telegram_topic_reply_to(tmp_path, monkeypatch):
    from app.services.uploader import send_file_to_telegram

    sample = tmp_path / "note.txt"
    sample.write_bytes(b"hello topic")
    captured_kwargs = []

    async def _fake_turbo(**kwargs):
        return SimpleNamespace(name="uploaded-handle")

    async def _fake_send_file(**kwargs):
        captured_kwargs.append(kwargs)
        return SimpleNamespace(id=100 + len(captured_kwargs))

    fake_client = SimpleNamespace(
        get_input_entity=AsyncMock(return_value="peer"),
        send_file=_fake_send_file,
    )
    monkeypatch.setattr("app.services.uploader.upload_file_turbo", _fake_turbo)

    await send_file_to_telegram(client=fake_client, file_path=sample, chat_id=-100123, topic_id=42)
    await send_file_to_telegram(client=fake_client, file_path=sample, chat_id=-100123, topic_id=None)
    await send_file_to_telegram(client=fake_client, file_path=sample, chat_id=-100123, topic_id=0)

    assert captured_kwargs[0]["reply_to"] == 42
    assert "reply_to" not in captured_kwargs[1]
    assert "reply_to" not in captured_kwargs[2]


def test_upload_routes_and_tasks_propagate_topic_fields(authorized_upload_client, tmp_path, monkeypatch):
    from app.socket_handlers import _item_to_state_dict

    monkeypatch.setattr("app.routes.upload.TEMP_UPLOAD_DIR", tmp_path)
    enqueued = []

    async def _fake_add_task(item, scheduled_at=None):
        enqueued.append(item)
        return item.id

    monkeypatch.setattr("app.routes.upload.queue_manager.add_task", _fake_add_task)

    # Reject non-positive topic_id
    bad_direct = authorized_upload_client.post(
        "/api/upload",
        files={"file": ("clip.mp4", b"abc", "video/mp4")},
        data={"chat_id": "-100999", "upload_id": "bad-topic-1", "topic_id": "0"},
    )
    assert bad_direct.status_code == 400

    # Direct upload forwards topic_id and topic_title
    res_direct = authorized_upload_client.post(
        "/api/upload",
        files={"file": ("clip.mp4", b"abc123", "video/mp4")},
        data={
            "chat_id": "-100999",
            "chat_name": "Forum Group",
            "upload_id": "topic-direct-1",
            "topic_id": "55",
            "topic_title": "  Releases  ",
        },
    )
    assert res_direct.status_code == 200
    assert res_direct.json()["topic_id"] == 55
    assert res_direct.json()["topic_title"] == "Releases"
    assert enqueued[-1].topic_id == 55
    assert enqueued[-1].topic_title == "Releases"

    # Chunked upload complete forwards topic_id and topic_title
    chunk_file = tmp_path / "topic-chunk-1_movie.mkv"
    chunk_file.write_bytes(b"movie-bytes")
    res_chunk = authorized_upload_client.post(
        "/api/upload/chunk/complete",
        json={
            "upload_id": "topic-chunk-1",
            "chat_id": -100999,
            "chat_name": "Forum Group",
            "filename": "movie.mkv",
            "topic_id": 77,
            "topic_title": "Anime",
        },
    )
    assert res_chunk.status_code == 200
    assert res_chunk.json()["topic_id"] == 77
    assert res_chunk.json()["topic_title"] == "Anime"
    chunk_item = enqueued[-1]
    assert chunk_item.topic_id == 77
    assert chunk_item.topic_title == "Anime"

    # Invalid negative topic_id on chunk complete
    chunk_file2 = tmp_path / "topic-chunk-2_movie.mkv"
    chunk_file2.write_bytes(b"movie-bytes")
    bad_chunk = authorized_upload_client.post(
        "/api/upload/chunk/complete",
        json={
            "upload_id": "topic-chunk-2",
            "chat_id": -100999,
            "filename": "movie.mkv",
            "topic_id": -5,
        },
    )
    assert bad_chunk.status_code == 400

    # Socket snapshot & GET /api/tasks include topic_id and topic_title
    state_dict = _item_to_state_dict(chunk_item)
    assert state_dict["topic_id"] == 77
    assert state_dict["topic_title"] == "Anime"

    from app.routes.upload import queue_manager as global_qm
    global_qm.tasks[chunk_item.id] = chunk_item
    try:
        tasks_res = authorized_upload_client.get("/api/tasks")
        assert tasks_res.status_code == 200
        matched = next(t for t in tasks_res.json() if t["id"] == chunk_item.id)
        assert matched["topic_id"] == 77
        assert matched["topic_title"] == "Anime"
    finally:
        global_qm.tasks.pop(chunk_item.id, None)


@pytest.mark.asyncio
async def test_multipart_upload_inherits_topic_id_on_every_part(tmp_path, monkeypatch):
    big = tmp_path / "split.bin"
    big.write_bytes(b"a" * 25)
    monkeypatch.setattr("app.services.queue_manager.SPLIT_THRESHOLD", 10)

    sent_topics = []

    async def _fake_send(**kwargs):
        sent_topics.append((kwargs["custom_filename"], kwargs.get("topic_id")))
        return SimpleNamespace(id=500 + len(sent_topics))

    monkeypatch.setattr("app.services.queue_manager.send_file_to_telegram", _fake_send)
    qm = QueueManager(max_concurrent=1)
    item = UploadItem(
        task_id="split-topic-1",
        file_path=big,
        original_filename="split.bin",
        chat_id=-100999,
        chat_name="Forum",
        topic_id=88,
        topic_title="Parts",
        is_temp_file=False,
    )
    fake_client = SimpleNamespace(is_user_authorized=AsyncMock(return_value=True))
    await qm._process_upload(item, client=fake_client)

    assert len(sent_topics) == 3
    assert all(tid == 88 for _, tid in sent_topics)


def test_upload_history_topic_migration_and_roundtrip(tmp_path, monkeypatch):
    import sqlite3
    import app.config as app_config
    from app.routes import history as history_mod

    db_file = tmp_path / "history_topics.db"
    with sqlite3.connect(str(db_file)) as conn:
        conn.execute(
            """
            CREATE TABLE upload_history (
                id TEXT PRIMARY KEY,
                user_id TEXT NOT NULL DEFAULT 'default',
                filename TEXT NOT NULL,
                file_size INTEGER NOT NULL,
                mime_type TEXT,
                chat_id TEXT NOT NULL,
                chat_name TEXT,
                message_id INTEGER,
                telegram_file_id TEXT,
                caption TEXT,
                send_as TEXT,
                status TEXT NOT NULL,
                error_message TEXT,
                created_at TEXT NOT NULL,
                completed_at TEXT,
                parts_count INTEGER DEFAULT 1
            );
            """
        )
        conn.execute(
            """
            INSERT INTO upload_history (
                id, user_id, filename, file_size, chat_id, send_as, status, created_at
            ) VALUES ('legacy-1', 'default', 'old.mp4', 100, '-1001', 'auto', 'completed', '2026-01-01 00:00:00');
            """
        )
        conn.commit()

    monkeypatch.setattr(app_config, "DB_PATH", str(db_file))
    monkeypatch.setattr("app.routes.history._get_verified_principal", lambda req: None)

    sample = tmp_path / "ep01.mkv"
    sample.write_bytes(b"ep-bytes")
    item = UploadItem(
        task_id="hist-topic-1",
        file_path=sample,
        original_filename="ep01.mkv",
        chat_id=-100999,
        chat_name="Forum Group",
        topic_id=91,
        topic_title="Season 1",
        is_temp_file=False,
    )
    item.status = UploadStatus.COMPLETED
    item.message_ids = [1234]

    async def _run():
        await history_mod.init_db()
        await history_mod.record_task_history(item)
        eng, _ = history_mod._override_pools.pop(str(db_file.resolve()), (None, None))
        return eng

    eng = asyncio.run(_run())
    try:
        with TestClient(app) as tc:
            res = tc.get("/api/history")
            assert res.status_code == 200
            rows = {r["id"]: r for r in res.json()}
            assert rows["legacy-1"]["topic_id"] is None
            assert rows["legacy-1"]["topic_title"] is None
            assert rows["hist-topic-1"]["topic_id"] == 91
            assert rows["hist-topic-1"]["topic_title"] == "Season 1"
    finally:
        if eng is not None:
            asyncio.run(eng.dispose())
        history_mod._override_pools.pop(str(db_file.resolve()), None)


@pytest.mark.asyncio
async def test_list_chat_topics_includes_closed_flag(monkeypatch):
    from unittest.mock import MagicMock
    from app.routes import chats as chats_mod

    open_topic = SimpleNamespace(id=1, title="General", unread_count=2, icon_color=0, top_message=10, closed=False)
    closed_topic = SimpleNamespace(id=2, title="Archive", unread_count=0, icon_color=1, top_message=20, closed=True)
    mock_topic = MagicMock(id=3, title="Mocked", unread_count=0, icon_color=2, top_message=30)

    fake_res = SimpleNamespace(topics=[open_topic, closed_topic, mock_topic], messages=[])
    fake_client = AsyncMock(return_value=fake_res)
    fake_resolved = SimpleNamespace(input_entity="peer", entity=SimpleNamespace(forum=True))

    monkeypatch.setattr(chats_mod, "_require_authorized_chat_client", AsyncMock(return_value=fake_client))
    monkeypatch.setattr(chats_mod, "_resolve_chat_target", AsyncMock(return_value=(fake_resolved, -100123, "Forum")))

    topics = await chats_mod.list_chat_topics(chat_id="-100123", request=SimpleNamespace(), limit=50, q=None, account_id=None)
    by_id = {t["id"]: t for t in topics}
    assert by_id[1]["closed"] is False
    assert by_id[2]["closed"] is True
    assert by_id[3]["closed"] is False


def test_max_concurrent_persists_across_queue_manager_reinit(monkeypatch):
    store = {}
    monkeypatch.setattr("app.services.app_settings_store.get_setting", lambda k, default=None: store.get(k, default))
    monkeypatch.setattr("app.services.app_settings_store.set_setting", lambda k, v: store.__setitem__(k, v))

    # Default when unset
    qm_default = QueueManager()
    assert qm_default.max_concurrent == 2

    # Persists and reloads across re-init
    assert qm_default.set_max_concurrent(4) == 4
    assert store["upload_max_concurrent"] == 4
    qm_reloaded = QueueManager()
    assert qm_reloaded.max_concurrent == 4

    # Clamps bounds cleanly
    assert qm_reloaded.set_max_concurrent(0) == 1
    assert QueueManager().max_concurrent == 1
    assert qm_reloaded.set_max_concurrent(99) == 10
    assert QueueManager().max_concurrent == 10

    # Explicit constructor override does not read persisted value
    assert QueueManager(max_concurrent=2).max_concurrent == 2


@pytest.mark.asyncio
async def test_transient_part_progress_reset_on_pause_retry_and_requeue(tmp_path):
    f = tmp_path / "reset.bin"
    f.write_bytes(b"x" * 1024)
    qm = QueueManager(max_concurrent=1)

    item = UploadItem("rst-1", f, "reset.bin", "me", is_temp_file=False)
    item.status = UploadStatus.UPLOADING
    item.part_progress = 62.5
    item.part_uploaded_bytes = 500
    item.part_total_bytes = 800
    item.speed = 1234.0
    item.eta = 12.0
    item.uploaded_bytes = 500
    item.completed_part_indices.add(1)
    qm.tasks[item.id] = item

    # Pause clears live speed/eta
    assert qm.pause_task(item.id) is True
    assert item.status == UploadStatus.PAUSED
    assert item.speed == 0.0
    assert item.eta == 0.0

    # Retry from FAILED clears part progress while preserving confirmed parts
    item.status = UploadStatus.FAILED
    item.part_progress = 50.0
    item.part_uploaded_bytes = 400
    item.part_total_bytes = 800
    item.speed = 999.0
    item.eta = 8.0
    assert qm.retry_task(item.id) is True
    assert item.status == UploadStatus.QUEUED
    assert item.part_progress == 0.0
    assert item.part_uploaded_bytes == 0
    assert item.part_total_bytes == 0
    assert item.speed == 0.0
    assert item.eta == 0.0
    assert item.completed_part_indices == {1}
    assert item.uploaded_bytes == 500

    # Scheduler reactivation from SCHEDULED clears part progress too
    item.status = UploadStatus.SCHEDULED
    item.scheduled_at = 0.001
    item.part_progress = 44.0
    item.part_uploaded_bytes = 300
    item.part_total_bytes = 700
    item.speed = 500.0
    item.eta = 5.0
    qm._is_running = True
    qm._queued_task_ids.discard(item.id)
    sched_task = asyncio.create_task(qm._scheduler_loop())
    try:
        for _ in range(30):
            if item.status == UploadStatus.QUEUED:
                break
            await asyncio.sleep(0.05)
    finally:
        qm._is_running = False
        sched_task.cancel()
        await asyncio.gather(sched_task, return_exceptions=True)

    assert item.status == UploadStatus.QUEUED
    assert item.part_progress == 0.0
    assert item.part_uploaded_bytes == 0
    assert item.part_total_bytes == 0
    assert item.speed == 0.0
    assert item.eta == 0.0


def test_batch_controls_broadcast_snapshot_and_chunk_status_reason(authorized_upload_client, tmp_path, monkeypatch):
    from app.routes.upload import queue_manager as global_qm

    snapshots = []
    emitted = []

    async def _fake_snapshot(user_id=None):
        snapshots.append(user_id)

    async def _fake_emit(event, payload, **kwargs):
        emitted.append((event, payload))

    monkeypatch.setattr("app.socket_handlers.broadcast_queue_snapshot", _fake_snapshot)
    monkeypatch.setattr("app.socket_handlers.sio.emit", _fake_emit)
    monkeypatch.setattr("app.routes.upload.TEMP_UPLOAD_DIR", tmp_path)
    monkeypatch.setattr("app.services.app_settings_store.set_setting", lambda k, v: None)

    prev_conc = global_qm.max_concurrent
    f = tmp_path / "batch.bin"
    f.write_bytes(b"data")
    t = UploadItem("batch-1", f, "batch.bin", "me", is_temp_file=False)
    global_qm.tasks["batch-1"] = t
    try:
        assert authorized_upload_client.post("/api/upload/batch/pause").status_code == 200
        assert authorized_upload_client.post("/api/upload/batch/resume").status_code == 200
        assert authorized_upload_client.post("/api/upload/batch/cancel").status_code == 200
        assert len(snapshots) == 3

        status_res = authorized_upload_client.get(
            "/api/upload/chunk/status",
            params={"upload_id": "missing-id", "filename": "gone.mkv"},
        )
        assert status_res.status_code == 200
        assert status_res.json()["exists"] is False
        assert status_res.json()["reason"] == "not_found"

        # Verify set_concurrency broadcasts settings:concurrency
        from app.main import app
        from app.auth import verify_admin_auth
        app.dependency_overrides[verify_admin_auth] = lambda: True
        try:
            conc_res = authorized_upload_client.post("/api/settings/concurrency", json={"max_concurrent": 3})
            assert conc_res.status_code == 200
            assert conc_res.json()["max_concurrent"] == 3
            assert ("settings:concurrency", {"max_concurrent": 3}) in emitted
        finally:
            app.dependency_overrides.pop(verify_admin_auth, None)
    finally:
        global_qm.tasks.pop("batch-1", None)
        global_qm.set_max_concurrent(prev_conc, persist=False)


def test_cleanup_stale_temp_files_subdirs_protection_and_update_dirs(tmp_path, monkeypatch):
    import os
    import time
    import app.main as main_mod
    from app.routes.upload import queue_manager as global_qm

    monkeypatch.setattr(main_mod, "TEMP_UPLOAD_DIR", tmp_path)
    now = time.time()
    old_ts = now - 90000   # 25h old
    mid_ts = now - 10800   # 3h old (must survive under 24h TTL)
    new_ts = now - 3600    # 1h old

    stale_top = tmp_path / "orphan_old.bin"
    stale_top.write_bytes(b"old")
    os.utime(stale_top, (old_ts, old_ts))

    recent_top = tmp_path / "paused_3h.bin"
    recent_top.write_bytes(b"keep")
    os.utime(recent_top, (mid_ts, mid_ts))

    tenant_dir = tmp_path / "u_tenant1"
    tenant_dir.mkdir()
    stale_tenant = tenant_dir / "dead_chunk.bin"
    stale_tenant.write_bytes(b"dead")
    os.utime(stale_tenant, (old_ts, old_ts))

    active_file = tenant_dir / "task-keep_video.mkv"
    active_file.write_bytes(b"active")
    os.utime(active_file, (old_ts, old_ts))
    active_meta = tenant_dir / "task-keep_video.mkv.chunks.json"
    active_meta.write_text('{"chunks":{"0":6}}', encoding="utf-8")
    os.utime(active_meta, (old_ts, old_ts))

    old_upd_dir = tmp_path / "tpotg_update_dead"
    old_upd_dir.mkdir()
    (old_upd_dir / "pkg.tar.gz").write_bytes(b"pkg")
    os.utime(old_upd_dir, (old_ts, old_ts))

    new_upd_dir = tmp_path / "tpotg_update_live"
    new_upd_dir.mkdir()
    (new_upd_dir / "pkg.tar.gz").write_bytes(b"pkg")
    os.utime(new_upd_dir, (new_ts, new_ts))

    item = UploadItem("task-keep", active_file, "video.mkv", "me", is_temp_file=True)
    item.status = UploadStatus.PAUSED
    global_qm.tasks["task-keep"] = item
    try:
        main_mod.cleanup_stale_temp_files()
        assert not stale_top.exists()
        assert recent_top.exists()
        assert not stale_tenant.exists()
        assert active_file.exists()
        assert active_meta.exists()
        assert not old_upd_dir.exists()
        assert new_upd_dir.exists()
    finally:
        global_qm.tasks.pop("task-keep", None)
