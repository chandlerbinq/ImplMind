"""入库 Worker 的处理逻辑（5.6）：认领、重试、幂等、失败、消息核对。

真实 PostgreSQL + 真实文件；Redis 用只记录 xack 的替身，sleep 用不真等的替身。
Stream 本身的行为（消费者组、崩溃恢复）见 test_ingest_worker_redis.py。
"""

import hashlib
from pathlib import Path

import pytest

from app.core.config import Settings
from app.ingest.repository import IngestRepository
from app.ingest.worker import IngestWorker, parse_message
from tests.db_helpers import fetch_all, fetch_one, insert_task, make_task_stale, seed
from tests.fakes import FakeEmbedder, vector_for

MD = (
    "# 部署手册\n\n## 3. 安装\n\n先安装依赖，然后启动服务。\n\n## 4. 运维\n\n定期备份数据库。\n"
).encode()

# 幂等测试要比较的列：任何一列在重复处理后发生变化，都说明处理不是幂等的
CHUNK_COLUMNS_SQL = (
    "SELECT chunk_index, content, heading_path, page_no, char_count "
    "FROM chunk WHERE doc_id=%s ORDER BY 1"
)


class FakeRedis:
    """只实现 Worker 在 handle() 里用到的 xack，并记录下来。"""

    def __init__(self) -> None:
        self.acked: list[str] = []

    async def xack(self, stream: str, group: str, entry_id: str) -> int:
        self.acked.append(entry_id)
        return 1


class Sleeper:
    def __init__(self) -> None:
        self.delays: list[float] = []

    async def __call__(self, seconds: float) -> None:
        self.delays.append(seconds)


@pytest.fixture
def upload_dir(tmp_path: Path) -> Path:
    root = tmp_path / "uploads"
    (root / "1").mkdir(parents=True)
    return root


@pytest.fixture
def env(pool, upload_dir: Path):
    class Env:
        pass

    e = Env()
    e.pool = pool
    e.repo = IngestRepository(pool)
    e.redis = FakeRedis()
    e.sleep = Sleeper()
    e.embedder = FakeEmbedder()
    e.upload_dir = upload_dir
    e.settings = Settings(  # type: ignore[call-arg]
        internal_token="a" * 32, upload_dir=upload_dir, _env_file=None
    )

    def make_worker(**overrides) -> IngestWorker:
        kwargs = {
            "settings": e.settings,
            "redis": e.redis,
            "repository": e.repo,
            "embedder": e.embedder,
            "sleep": e.sleep,
        }
        kwargs.update(overrides)
        return IngestWorker(**kwargs)

    e.worker = make_worker()
    e.make_worker = make_worker
    return e


def write_file(upload_dir: Path, data: bytes = MD, name: str = "abc.md") -> tuple[str, str]:
    (upload_dir / "1" / name).write_bytes(data)
    return f"1/{name}", hashlib.sha256(data).hexdigest()


async def seed_indexable(env, data: bytes = MD, **kw):
    path, digest = write_file(env.upload_dir, data, name=kw.pop("name", "abc.md"))
    s = await seed(env.pool, storage_path=path, file_hash=digest, file_size=len(data), **kw)
    return s, path, digest


def fields(s, path: str, digest: str, action: str = "index", **override) -> dict[str, str]:
    base = {
        "taskId": str(s.task_id),
        "action": action,
        "docId": str(s.doc_id),
        "kbId": str(s.kb_id),
        "filePath": path,
        "fileHash": digest,
    }
    base.update(override)
    return base


async def task_row(env, task_id: int):
    return await fetch_one(
        env.pool, "SELECT status, attempts, error_msg FROM ingest_task WHERE id=%s", (task_id,)
    )


async def doc_row(env, doc_id: int):
    return await fetch_one(
        env.pool, "SELECT status, chunk_count, error_msg FROM document WHERE id=%s", (doc_id,)
    )


async def chunk_count(env, doc_id: int) -> int:
    return (await fetch_one(env.pool, "SELECT count(*) FROM chunk WHERE doc_id=%s", (doc_id,)))[0]


# ===========================================================================
# 消息解析
# ===========================================================================


def test_parse_message_reads_all_fields() -> None:
    m = parse_message(
        "1-0",
        {
            "taskId": "7",
            "action": "index",
            "docId": "3",
            "kbId": "2",
            "filePath": "2/a.pdf",
            "fileHash": "ab",
        },
    )
    assert (m.task_id, m.action, m.doc_id, m.kb_id, m.file_path, m.file_hash) == (
        7,
        "index",
        3,
        2,
        "2/a.pdf",
        "ab",
    )


def test_parse_message_for_delete_kb_has_only_kb_id() -> None:
    m = parse_message(
        "1-0",
        {
            "taskId": "9",
            "action": "delete_kb",
            "kbId": "2",
            "docId": "",
            "filePath": "",
            "fileHash": "",
        },
    )
    assert (m.doc_id, m.file_path, m.file_hash) == (None, None, None) and m.kb_id == 2


@pytest.mark.parametrize(
    "bad",
    [
        {},
        {"taskId": ""},
        {"taskId": "abc"},
        {"taskId": "0"},
        {"taskId": "-5"},
        {"taskId": "1.5"},
        {"taskId": "7; DROP"},
    ],
)
def test_parse_message_rejects_unusable_task_ids(bad: dict) -> None:
    assert parse_message("1-0", bad) is None


# ===========================================================================
# 正常路径
# ===========================================================================


async def test_index_succeeds_end_to_end(env) -> None:
    s, path, digest = await seed_indexable(env)
    await env.worker.handle("10-0", fields(s, path, digest))

    assert await task_row(env, s.task_id) == ("SUCCEEDED", 1, None)
    assert await doc_row(env, s.doc_id) == ("READY", 2, None)
    saved = await fetch_all(
        env.pool,
        "SELECT chunk_index, heading_path, content FROM chunk WHERE doc_id=%s ORDER BY 1",
        (s.doc_id,),
    )
    assert [r[1] for r in saved] == ["手册 > 部署手册 > 3. 安装", "手册 > 部署手册 > 4. 运维"]
    assert env.redis.acked == ["10-0"]
    assert env.sleep.delays == []  # 一次成功，不应有任何等待


async def test_stored_vectors_belong_to_their_chunks(env) -> None:
    s, path, digest = await seed_indexable(env)
    await env.worker.handle("10-0", fields(s, path, digest))
    contents = await fetch_all(
        env.pool, "SELECT content FROM chunk WHERE doc_id=%s ORDER BY chunk_index", (s.doc_id,)
    )
    # 取回向量与该 chunk 内容应得的向量比较（假向量化客户端的向量由内容决定）
    row = await fetch_one(
        env.pool, "SELECT embedding FROM chunk WHERE doc_id=%s AND chunk_index=0", (s.doc_id,)
    )
    assert row[0].to_list() == vector_for(contents[0][0])


async def test_empty_document_becomes_ready_with_zero_chunks(env) -> None:
    s, path, digest = await seed_indexable(env, b"")
    await env.worker.handle("10-0", fields(s, path, digest))
    assert await doc_row(env, s.doc_id) == ("READY", 0, None)
    assert (
        await task_row(env, s.task_id)[0]
        if False
        else (await task_row(env, s.task_id))[0] == "SUCCEEDED"
    )


async def test_reindex_replaces_old_chunks(env) -> None:
    s, path, digest = await seed_indexable(env)
    await env.worker.handle("10-0", fields(s, path, digest))
    assert await chunk_count(env, s.doc_id) == 2

    # Java 的 reindex：文件内容变了、哈希更新、文档回到 PENDING、新建任务
    new_data = "# 新版手册\n\n只剩一节内容。\n".encode()
    new_path, new_digest = write_file(env.upload_dir, new_data, name="abc.md")
    async with env.pool.connection() as conn:
        await conn.execute(
            "UPDATE document SET status='PENDING', file_hash=%s WHERE id=%s", (new_digest, s.doc_id)
        )
    t2 = await insert_task(env.pool, action="reindex", kb_id=s.kb_id, doc_id=s.doc_id)

    await env.worker.handle(
        "11-0",
        {
            "taskId": str(t2),
            "action": "reindex",
            "docId": str(s.doc_id),
            "kbId": str(s.kb_id),
            "filePath": new_path,
            "fileHash": new_digest,
        },
    )

    saved = await fetch_all(
        env.pool,
        "SELECT chunk_index, heading_path FROM chunk WHERE doc_id=%s ORDER BY 1",
        (s.doc_id,),
    )
    assert saved == [(0, "手册 > 新版手册")]  # 旧的两条被换掉，没有残留也没有重复
    assert (await doc_row(env, s.doc_id))[:2] == ("READY", 1)
    assert env.redis.acked == ["10-0", "11-0"]


# ===========================================================================
# 幂等：同一个任务被重复处理（必须有测试）
# ===========================================================================


async def test_redelivered_message_of_a_finished_task_is_skipped(env) -> None:
    s, path, digest = await seed_indexable(env)
    await env.worker.handle("10-0", fields(s, path, digest))
    calls_after_first = len(env.embedder.calls)
    before = await fetch_all(
        env.pool, "SELECT chunk_index, content FROM chunk WHERE doc_id=%s ORDER BY 1", (s.doc_id,)
    )

    await env.worker.handle("10-1", fields(s, path, digest))  # 同一个任务，消息重复投递

    assert len(env.embedder.calls) == calls_after_first  # 没有再次调用向量化（不浪费钱）
    assert (
        await fetch_all(
            env.pool,
            "SELECT chunk_index, content FROM chunk WHERE doc_id=%s ORDER BY 1",
            (s.doc_id,),
        )
        == before
    )
    assert (await task_row(env, s.task_id))[:2] == ("SUCCEEDED", 1)  # attempts 没被重复消费推高
    assert env.redis.acked == ["10-0", "10-1"]  # 重复的消息也要确认，否则会一直留在待处理列表


async def test_concurrent_deliveries_of_the_same_task_produce_one_set_of_chunks(env) -> None:
    import asyncio

    s, path, digest = await seed_indexable(env)
    workers = [env.make_worker(embedder=FakeEmbedder()) for _ in range(4)]
    await asyncio.gather(
        *[w.handle(f"10-{i}", fields(s, path, digest)) for i, w in enumerate(workers)]
    )

    assert await chunk_count(env, s.doc_id) == 2  # 不是 8
    indexes = await fetch_all(
        env.pool, "SELECT chunk_index FROM chunk WHERE doc_id=%s ORDER BY 1", (s.doc_id,)
    )
    assert indexes == [(0,), (1,)]
    assert (await doc_row(env, s.doc_id))[:2] == ("READY", 2)
    assert len(env.redis.acked) == 4  # 每条消息都被确认


async def test_running_the_same_index_twice_leaves_identical_data(env) -> None:
    # 崩溃恢复场景：任务停在 PROCESSING，被重新认领后再跑一遍，结果应与第一次完全相同
    s, path, digest = await seed_indexable(env)
    await env.worker.handle("10-0", fields(s, path, digest))
    first = await fetch_all(
        env.pool,
        CHUNK_COLUMNS_SQL,
        (s.doc_id,),
    )

    async with env.pool.connection() as conn:  # 模拟"处理完但确认前崩溃"：任务和文档都回到处理中
        await conn.execute(
            "UPDATE ingest_task SET status='PROCESSING', finished_at=NULL WHERE id=%s", (s.task_id,)
        )
        await conn.execute("UPDATE document SET status='PROCESSING' WHERE id=%s", (s.doc_id,))
    await env.worker.handle("10-1", fields(s, path, digest))

    assert (
        await fetch_all(
            env.pool,
            CHUNK_COLUMNS_SQL,
            (s.doc_id,),
        )
        == first
    )
    assert (await task_row(env, s.task_id))[:2] == ("SUCCEEDED", 2)


async def test_delete_doc_is_idempotent(env) -> None:
    s, path, digest = await seed_indexable(env)
    await env.worker.handle("10-0", fields(s, path, digest))
    t = await insert_task(env.pool, action="delete_doc", kb_id=s.kb_id, doc_id=s.doc_id)
    msg = {
        "taskId": str(t),
        "action": "delete_doc",
        "docId": str(s.doc_id),
        "kbId": "",
        "filePath": "",
        "fileHash": "",
    }

    await env.worker.handle("11-0", msg)
    assert await chunk_count(env, s.doc_id) == 0
    assert (await task_row(env, t))[0] == "SUCCEEDED"

    await env.worker.handle("11-1", msg)  # 重复投递：不报错，不改变结果
    assert await chunk_count(env, s.doc_id) == 0
    assert env.redis.acked[-2:] == ["11-0", "11-1"]


async def test_delete_doc_runs_again_as_a_fresh_task_without_error(env) -> None:
    # 不同的任务、同一个目标（chunk 已经没了）：删除类任务重复执行无副作用
    s, path, digest = await seed_indexable(env)
    for i in range(2):
        t = await insert_task(env.pool, action="delete_doc", kb_id=s.kb_id, doc_id=s.doc_id)
        await env.worker.handle(
            f"11-{i}", {"taskId": str(t), "action": "delete_doc", "docId": str(s.doc_id)}
        )
        assert (await task_row(env, t))[0] == "SUCCEEDED"


async def test_delete_kb_removes_every_chunk_of_the_kb_and_only_that_kb(env) -> None:
    a, pa, da = await seed_indexable(env, kb_name="A", name="a.md")
    b, pb, db = await seed_indexable(env, kb_name="B", username="u2", name="b.md")
    await env.worker.handle("10-0", fields(a, pa, da))
    await env.worker.handle("10-1", fields(b, pb, db))

    t = await insert_task(env.pool, action="delete_kb", kb_id=a.kb_id)
    await env.worker.handle("11-0", {"taskId": str(t), "action": "delete_kb", "kbId": str(a.kb_id)})

    assert await chunk_count(env, a.doc_id) == 0
    assert await chunk_count(env, b.doc_id) == 2  # 别的知识库不受影响
    assert (await task_row(env, t))[0] == "SUCCEEDED"


# ===========================================================================
# 认领与次数上限（5.6 防重复消费、崩溃恢复）
# ===========================================================================


async def make_stale(env, task_id: int, seconds: float = 3600) -> None:
    await make_task_stale(env.pool, task_id, seconds)


async def test_a_recently_updated_exhausted_task_is_left_alone_and_acked(env) -> None:
    # 次数用尽、但刚刚还有更新：可能仍在处理（比如补偿投递产生的重复消息），不能动它
    s, path, digest = await seed_indexable(
        env, task_status="PROCESSING", attempts=3, doc_status="PROCESSING"
    )
    await env.worker.handle("10-0", fields(s, path, digest))
    assert env.embedder.calls == []
    assert (await task_row(env, s.task_id))[:2] == ("PROCESSING", 3)  # 没被改动
    assert (await doc_row(env, s.doc_id))[0] == "PROCESSING"
    assert env.redis.acked == ["10-0"]


async def test_a_stale_exhausted_index_task_is_failed_together_with_its_document(env) -> None:
    # 第 3 次处理中途崩溃：任务和文档都停在 PROCESSING，再也认领不到。收尾后可以重新入库
    s, path, digest = await seed_indexable(
        env, task_status="PROCESSING", attempts=3, doc_status="PROCESSING"
    )
    await make_stale(env, s.task_id)
    await env.worker.handle("10-0", fields(s, path, digest))
    assert env.embedder.calls == []  # 没有再处理
    status, attempts, error = await task_row(env, s.task_id)
    assert (status, attempts, error) == ("FAILED", 3, "处理多次中断，已放弃")
    assert (await doc_row(env, s.doc_id))[::2] == ("FAILED", "处理多次中断，已放弃")
    assert (await fetch_one(env.pool, "SELECT finished_at FROM ingest_task WHERE id=%s",
                            (s.task_id,)))[0] is not None  # fmt: skip
    assert env.redis.acked == ["10-0"]


async def test_a_stale_exhausted_reindex_task_fails_its_document_too(env) -> None:
    s, path, digest = await seed_indexable(
        env, action="reindex", task_status="PROCESSING", attempts=3, doc_status="PROCESSING"
    )
    await make_stale(env, s.task_id)
    await env.worker.handle("10-0", fields(s, path, digest, action="reindex"))
    assert (await task_row(env, s.task_id))[0] == "FAILED"
    assert (await doc_row(env, s.doc_id))[0] == "FAILED"


async def test_closing_out_does_not_touch_a_document_that_is_not_processing(env) -> None:
    # 文档已经是 READY（比如重新入库前的旧状态）：只收尾任务，不改文档
    s, path, digest = await seed_indexable(
        env, task_status="PROCESSING", attempts=3, doc_status="READY"
    )
    await make_stale(env, s.task_id)
    await env.worker.handle("10-0", fields(s, path, digest))
    assert (await task_row(env, s.task_id))[0] == "FAILED"
    assert (await doc_row(env, s.doc_id))[0] == "READY"


async def test_closing_out_a_delete_task_does_not_touch_the_document(env) -> None:
    s, path, digest = await seed_indexable(
        env, action="delete_doc", task_status="PROCESSING", attempts=3, doc_status="PROCESSING"
    )
    await make_stale(env, s.task_id)
    await env.worker.handle("10-0", fields(s, path, digest, action="delete_doc"))
    assert (await task_row(env, s.task_id))[0] == "FAILED"
    assert (await doc_row(env, s.doc_id))[0] == "PROCESSING"


@pytest.mark.parametrize("final", ["SUCCEEDED", "FAILED"])
async def test_a_finished_task_is_never_closed_out_again(env, final: str) -> None:
    s, path, digest = await seed_indexable(env, task_status=final, attempts=3, doc_status="READY")
    await make_stale(env, s.task_id)
    await env.worker.handle("10-0", fields(s, path, digest))
    assert (await task_row(env, s.task_id))[:2] == (final, 3)
    assert env.redis.acked == ["10-0"]


async def test_a_stale_task_with_attempts_left_is_processed_not_closed_out(env) -> None:
    # 第 2 次处理崩溃后重新投递：还有一次机会，照常处理
    s, path, digest = await seed_indexable(
        env, task_status="PROCESSING", attempts=2, doc_status="PROCESSING"
    )
    await make_stale(env, s.task_id)
    await env.worker.handle("10-0", fields(s, path, digest))
    assert (await task_row(env, s.task_id))[:2] == ("SUCCEEDED", 3)
    assert (await doc_row(env, s.doc_id))[0] == "READY"


async def test_the_message_stays_pending_when_closing_out_fails(env) -> None:
    # 收尾时数据库不可用：不确认消息，等下一次回收
    class BrokenRepo(IngestRepository):
        async def fail_exhausted(self, task_id, max_attempts, stale_after_s):
            raise ConnectionError("数据库不可用")

    s, path, digest = await seed_indexable(
        env, task_status="PROCESSING", attempts=3, doc_status="PROCESSING"
    )
    await make_stale(env, s.task_id)
    worker = env.make_worker(repository=BrokenRepo(env.pool))
    await worker.handle("10-0", fields(s, path, digest))
    assert env.redis.acked == []
    assert (await task_row(env, s.task_id))[0] == "PROCESSING"
    # 数据库恢复后，再次投递即可收尾
    await env.worker.handle("10-0", fields(s, path, digest))
    assert (await task_row(env, s.task_id))[0] == "FAILED"
    assert env.redis.acked == ["10-0"]


async def test_the_staleness_window_follows_the_reclaim_idle_time(env) -> None:
    s, path, digest = await seed_indexable(
        env, task_status="PROCESSING", attempts=3, doc_status="PROCESSING"
    )
    await make_stale(env, s.task_id, seconds=120)
    await env.make_worker(reclaim_min_idle_ms=300_000).handle("1-0", fields(s, path, digest))
    assert (await task_row(env, s.task_id))[0] == "PROCESSING"  # 2 分钟 < 5 分钟
    await env.make_worker(reclaim_min_idle_ms=60_000).handle("2-0", fields(s, path, digest))
    assert (await task_row(env, s.task_id))[0] == "FAILED"  # 2 分钟 > 1 分钟


async def test_stale_message_for_unknown_task_is_acked_and_ignored(env) -> None:
    await env.worker.handle("10-0", {"taskId": "999999", "action": "index"})
    assert env.redis.acked == ["10-0"]


@pytest.mark.parametrize(
    "bad", [{}, {"taskId": "not-a-number"}, {"action": "index"}, {"taskId": "-1"}]
)
async def test_malformed_messages_are_acked_and_dropped(env, bad: dict) -> None:
    await env.worker.handle("10-0", bad)
    assert env.redis.acked == ["10-0"]  # 不确认就会被反复投递，永远卡在待处理列表里


async def test_crashed_task_in_processing_can_be_reclaimed_and_finished(env) -> None:
    s, path, digest = await seed_indexable(
        env, task_status="PROCESSING", attempts=1, doc_status="PROCESSING"
    )
    await env.worker.handle("10-0", fields(s, path, digest))
    assert (await task_row(env, s.task_id))[:2] == ("SUCCEEDED", 2)
    assert (await doc_row(env, s.doc_id))[:2] == ("READY", 2)


# ===========================================================================
# 重试：最多 3 次（含首次），间隔 5 秒、30 秒（5.6）
# ===========================================================================


async def test_transient_failure_then_success_waits_five_seconds(env) -> None:
    env.worker = env.make_worker(embedder=FakeEmbedder(fail_times=1))
    s, path, digest = await seed_indexable(env)
    await env.worker.handle("10-0", fields(s, path, digest))

    assert env.sleep.delays == [5.0]
    assert (await task_row(env, s.task_id))[:2] == ("SUCCEEDED", 2)
    assert (await doc_row(env, s.doc_id))[:2] == ("READY", 2)
    assert env.redis.acked == ["10-0"]


async def test_two_failures_then_success_waits_five_then_thirty_seconds(env) -> None:
    env.worker = env.make_worker(embedder=FakeEmbedder(fail_times=2))
    s, path, digest = await seed_indexable(env)
    await env.worker.handle("10-0", fields(s, path, digest))

    assert env.sleep.delays == [5.0, 30.0]
    assert (await task_row(env, s.task_id))[:2] == ("SUCCEEDED", 3)


async def test_three_failures_mark_task_and_document_failed_and_ack(env) -> None:
    embedder = FakeEmbedder(fail_times=99)
    env.worker = env.make_worker(embedder=embedder)
    s, path, digest = await seed_indexable(env)
    await env.worker.handle("10-0", fields(s, path, digest))

    assert len(embedder.calls) == 3  # 含首次，共 3 次
    assert env.sleep.delays == [5.0, 30.0]  # 两次失败之间各等一次，最后一次失败后不再等
    status, attempts, error = await task_row(env, s.task_id)
    assert (status, attempts) == ("FAILED", 3)
    assert "已重试 3 次" in error and "向量化" in error
    assert (await doc_row(env, s.doc_id))[0] == "FAILED"
    assert (await doc_row(env, s.doc_id))[2] == error  # 用户在文档列表里看到同样的原因
    assert await chunk_count(env, s.doc_id) == 0
    assert env.redis.acked == ["10-0"]


async def test_attempts_never_exceed_the_configured_maximum(env) -> None:
    settings = Settings(
        internal_token="a" * 32, upload_dir=env.upload_dir, ingest_max_attempts=2, _env_file=None
    )  # type: ignore[call-arg]
    embedder = FakeEmbedder(fail_times=99)
    env.worker = env.make_worker(settings=settings, embedder=embedder)
    s, path, digest = await seed_indexable(env)
    await env.worker.handle("10-0", fields(s, path, digest))
    assert len(embedder.calls) == 2 and env.sleep.delays == [5.0]
    assert (await task_row(env, s.task_id))[1] == 2


async def test_unexpected_exceptions_are_retried_and_reported_without_details(env) -> None:
    class Boom:
        async def embed(self, texts):
            raise RuntimeError("连接串 postgresql://user:hunter2@db/x 泄漏")

    env.worker = env.make_worker(embedder=Boom())
    s, path, digest = await seed_indexable(env)
    await env.worker.handle("10-0", fields(s, path, digest))

    status, attempts, error = await task_row(env, s.task_id)
    assert (status, attempts) == ("FAILED", 3)
    assert "RuntimeError" in error  # 给出异常类型便于排查
    assert "hunter2" not in error and "postgresql" not in error  # 但绝不暴露异常内容
    assert env.sleep.delays == [5.0, 30.0]


# ===========================================================================
# 永久失败：不重试、不等待
# ===========================================================================


@pytest.mark.parametrize(
    ("data", "file_type", "name", "message"),
    [
        (b"not a pdf at all", "pdf", "bad.pdf", "PDF"),
        (b"PK\x03\x04garbage", "docx", "bad.docx", "Word"),
        ("正文".encode("gbk"), "md", "bad.md", "UTF-8"),
    ],
)
async def test_unparseable_file_fails_immediately_without_waiting(
    env, data, file_type, name, message
) -> None:
    s, path, digest = await seed_indexable(
        env, data, file_type=file_type, file_name=name, name=name
    )
    await env.worker.handle("10-0", fields(s, path, digest))

    status, attempts, error = await task_row(env, s.task_id)
    assert (status, attempts) == ("FAILED", 1)  # 只处理了一次
    assert message in error
    assert env.sleep.delays == []  # 重试没有意义，不等 5 秒
    assert env.embedder.calls == []
    assert (await doc_row(env, s.doc_id))[0] == "FAILED"
    assert env.redis.acked == ["10-0"]


async def test_hash_mismatch_fails_permanently(env) -> None:
    s, path, _ = await seed_indexable(env)
    async with env.pool.connection() as conn:
        await conn.execute("UPDATE document SET file_hash=%s WHERE id=%s", ("f" * 64, s.doc_id))
    await env.worker.handle("10-0", fields(s, path, "f" * 64))
    assert "哈希" in (await task_row(env, s.task_id))[2]
    assert env.sleep.delays == [] and env.embedder.calls == []


@pytest.mark.parametrize("bad_path", ["../outside.md", "/etc/passwd", "1/../../x.md", ""])
async def test_path_traversal_in_database_record_is_rejected_without_reading(
    env, bad_path: str
) -> None:
    s, _, digest = await seed_indexable(env)
    async with env.pool.connection() as conn:
        await conn.execute("UPDATE document SET storage_path=%s WHERE id=%s", (bad_path, s.doc_id))
    await env.worker.handle("10-0", fields(s, bad_path, digest, filePath=bad_path or ""))
    status, attempts, error = await task_row(env, s.task_id)
    assert (status, attempts) == ("FAILED", 1)
    assert env.embedder.calls == []
    assert bad_path not in error or bad_path == ""  # 错误消息不回显路径


async def test_symlink_escape_is_rejected(env, tmp_path: Path) -> None:
    secret = tmp_path / "secret.md"
    secret.write_text("# 机密\n\n不应被入库", encoding="utf-8")
    (env.upload_dir / "1" / "link.md").symlink_to(secret)
    digest = hashlib.sha256(secret.read_bytes()).hexdigest()  # 哈希都对得上，路径检查仍然要拦住
    s = await seed(env.pool, storage_path="1/link.md", file_hash=digest)
    await env.worker.handle("10-0", fields(s, "1/link.md", digest))
    assert (await task_row(env, s.task_id))[0] == "FAILED"
    assert await chunk_count(env, s.doc_id) == 0
    assert env.embedder.calls == []


async def test_missing_file_is_retried_then_fails(env) -> None:
    s = await seed(env.pool, storage_path="1/missing.md", file_hash="a" * 64)
    await env.worker.handle("10-0", fields(s, "1/missing.md", "a" * 64))
    assert env.sleep.delays == [5.0, 30.0]  # 共享卷偶发问题，值得重试
    assert "找不到" in (await task_row(env, s.task_id))[2]


async def test_deleted_document_fails_the_task_without_touching_the_document(env) -> None:
    s, path, digest = await seed_indexable(env, deleted=True)
    await env.worker.handle("10-0", fields(s, path, digest))
    status, _, error = await task_row(env, s.task_id)
    assert status == "FAILED" and "已被删除" in error  # 明确告诉用户原因，而不是笼统的"状态不允许"
    assert env.embedder.calls == []


async def test_document_in_another_kb_than_the_task_is_rejected(env) -> None:
    # 任务记录说 kb_id=B，文档实际属于 A。如果照任务的 kb_id 写入，这份文档的 chunk 会带着错误的
    # kb_id：检索的权限过滤靠 chunk.kb_id，结果是 A 的内容被 B 的成员检索到、A 的成员反而检索不到
    a, pa, da = await seed_indexable(env, kb_name="A", name="a.md")
    b = await seed(env.pool, kb_name="B", username="u2", storage_path=pa, file_hash=da)
    async with env.pool.connection() as conn:  # 把任务改指向 B，文档仍属于 A
        await conn.execute(
            "UPDATE ingest_task SET doc_id=%s, kb_id=%s WHERE id=%s", (a.doc_id, b.kb_id, b.task_id)
        )

    await env.worker.handle("10-0", {"taskId": str(b.task_id)})

    status, _, error = await task_row(env, b.task_id)
    assert status == "FAILED" and "知识库不一致" in error
    assert await chunk_count(env, a.doc_id) == 0
    assert env.embedder.calls == []


async def test_document_already_ready_is_not_overwritten_by_a_new_index_task(env) -> None:
    # 任务可认领，但文档已经 READY（状态不一致）：不能被覆盖
    s, path, digest = await seed_indexable(env, doc_status="READY")
    await env.worker.handle("10-0", fields(s, path, digest))
    assert (await doc_row(env, s.doc_id))[0] == "READY"
    assert (await task_row(env, s.task_id))[0] == "FAILED"
    assert env.embedder.calls == []


# ===========================================================================
# 不信任消息内容：以数据库为准
# ===========================================================================


@pytest.mark.parametrize(
    ("override", "field"),
    [
        ({"action": "delete_kb"}, "action"),
        ({"docId": "999"}, "docId"),
        ({"kbId": "999"}, "kbId"),
        ({"filePath": "1/other.md"}, "filePath"),
        ({"fileHash": "e" * 64}, "fileHash"),
    ],
)
async def test_message_that_disagrees_with_the_database_fails_the_task(
    env, override, field
) -> None:
    s, path, digest = await seed_indexable(env)
    await env.worker.handle("10-0", fields(s, path, digest, **override))
    status, attempts, error = await task_row(env, s.task_id)
    assert (status, attempts) == ("FAILED", 1)
    assert field in error and "不一致" in error
    assert env.embedder.calls == [] and await chunk_count(env, s.doc_id) == 0
    assert env.sleep.delays == []


async def test_forged_delete_kb_message_cannot_delete_another_kb(env) -> None:
    # 伪造：任务记录是 index（docId=…），消息却声称是 delete_kb 并指向别的知识库
    a, pa, da = await seed_indexable(env, kb_name="A", name="a.md")
    b, pb, db = await seed_indexable(env, kb_name="B", username="u2", name="b.md")
    await env.worker.handle("10-0", fields(b, pb, db))
    assert await chunk_count(env, b.doc_id) == 2

    await env.worker.handle(
        "11-0", {"taskId": str(a.task_id), "action": "delete_kb", "kbId": str(b.kb_id)}
    )

    assert await chunk_count(env, b.doc_id) == 2  # B 的数据毫发无损
    assert (await task_row(env, a.task_id))[0] == "FAILED"


async def test_message_fields_are_optional_and_the_database_is_authoritative(env) -> None:
    s, path, digest = await seed_indexable(env)
    await env.worker.handle("10-0", {"taskId": str(s.task_id)})  # 只有 taskId 也能处理
    assert (await task_row(env, s.task_id))[0] == "SUCCEEDED"
    assert await chunk_count(env, s.doc_id) == 2


async def test_task_does_not_stay_processing_when_the_write_guard_refuses(env) -> None:
    # 向量化期间，另一个 Worker 已经把文档做成了 READY：本次结果必须被丢弃（旧数据不被覆盖），
    # 同时任务要到达终态，而不是永远停在 PROCESSING（那样消息会被反复回收、用户看到永远在处理中）
    s, path, digest = await seed_indexable(env)

    class RacingEmbedder(FakeEmbedder):
        async def embed(self, texts):
            async with env.pool.connection() as conn:
                await conn.execute(
                    "UPDATE document SET status='READY', chunk_count=7 WHERE id=%s", (s.doc_id,)
                )
            return await super().embed(texts)

    env.worker = env.make_worker(embedder=RacingEmbedder())
    await env.worker.handle("10-0", fields(s, path, digest))

    status, _, error = await task_row(env, s.task_id)
    assert status == "FAILED" and "状态已变化" in error  # 终态，并说明原因
    assert await chunk_count(env, s.doc_id) == 0  # 本次结果没有写入
    assert (await doc_row(env, s.doc_id))[:2] == (
        "READY",
        7,
    )  # 别人的结果没有被覆盖，文档也没被我们标成 FAILED
    assert env.redis.acked == ["10-0"]


async def test_failed_delete_task_never_touches_any_document(env) -> None:
    # delete_doc 失败时只能标记任务失败，文档状态由 Java 和 index 流程管理，delete 任务不能碰它。
    # 场景要足够严苛：文档此刻恰好是 PROCESSING（比如同时有一个进行中的 reindex）。
    # 这时仓储层的 "WHERE status='PROCESSING'" 条件挡不住，Worker 层的判断是唯一的防线
    from app.ingest.errors import RetryableIngestError

    s, path, digest = await seed_indexable(env)
    async with env.pool.connection() as conn:
        await conn.execute(
            "UPDATE document SET status='PROCESSING', chunk_count=5 WHERE id=%s", (s.doc_id,)
        )
    t = await insert_task(env.pool, action="delete_doc", kb_id=s.kb_id, doc_id=s.doc_id)

    async def failing(**kwargs):
        raise RetryableIngestError("删除时数据库超时")

    env.repo.delete_doc_chunks = failing
    await env.worker.handle(
        "11-0", {"taskId": str(t), "action": "delete_doc", "docId": str(s.doc_id)}
    )

    assert (await task_row(env, t))[0] == "FAILED"
    # 文档仍是 PROCESSING，没有被这个失败的删除任务置成 FAILED，error_msg 也没被写
    assert await doc_row(env, s.doc_id) == ("PROCESSING", 5, None)


# ===========================================================================
# 确认语义
# ===========================================================================


async def test_message_is_not_acked_when_the_failure_state_cannot_be_written(env) -> None:
    # 连"写失败状态"都出了异常（如数据库不可用）：不能确认，让消息留在待处理列表等重新认领
    s, path, digest = await seed_indexable(
        env, b"not a pdf", file_type="pdf", file_name="x.pdf", name="x.pdf"
    )

    async def broken_fail(**kwargs):
        raise ConnectionError("db down")

    env.repo.fail = broken_fail
    await env.worker.handle("10-0", fields(s, path, digest))
    assert env.redis.acked == []


async def test_trace_id_is_set_per_task_and_cleared_afterwards(env) -> None:
    from app.core.logging import trace_id_var

    s, path, digest = await seed_indexable(env)
    seen = []
    original = env.repo.claim_task

    async def spying_claim(*a, **kw):
        seen.append(trace_id_var.get())
        return await original(*a, **kw)

    env.repo.claim_task = spying_claim
    await env.worker.handle("10-0", fields(s, path, digest))
    assert seen == [f"task{s.task_id}"]
    assert trace_id_var.get() is None
