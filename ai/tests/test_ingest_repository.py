"""入库仓储层：状态机、原子替换、幂等、写权限边界。需要真实 PostgreSQL。"""

import ast
import re
from pathlib import Path

import pytest

from app.ingest.chunker import Chunk
from app.ingest.repository import ChunkRow, IngestRepository
from tests.db_helpers import fetch_all, fetch_one, insert_task, make_task_stale, seed

VEC = [0.5] + [0.0] * 1023


def rows(n: int, *, text: str = "内容", start: int = 0) -> list[ChunkRow]:
    return [
        ChunkRow(
            Chunk(start + i, f"手册\n{text}{i}", "手册", i + 1, len(f"手册\n{text}{i}")),
            VEC,
            f"手册 {text}{i}",
        )
        for i in range(n)
    ]


@pytest.fixture
def repo(pool) -> IngestRepository:
    return IngestRepository(pool)


# ===========================================================================
# 认领任务：防重复消费（5.6）
# ===========================================================================


async def test_claim_marks_processing_and_counts_the_attempt(pool, repo) -> None:
    s = await seed(pool)
    task = await repo.claim_task(s.task_id, 3)
    assert task is not None
    assert (task.id, task.doc_id, task.kb_id, task.action, task.attempts) == (
        s.task_id,
        s.doc_id,
        s.kb_id,
        "index",
        1,
    )
    status, started = await fetch_one(
        pool, "SELECT status, started_at FROM ingest_task WHERE id=%s", (s.task_id,)
    )
    assert status == "PROCESSING" and started is not None


async def test_claim_can_be_repeated_until_max_attempts_then_refuses(pool, repo) -> None:
    # 含首次最多 3 次：这是崩溃重启或重复投递时防止无限重试的最后一道闸
    s = await seed(pool)
    attempts = [(await repo.claim_task(s.task_id, 3)).attempts for _ in range(3)]
    assert attempts == [1, 2, 3]
    assert await repo.claim_task(s.task_id, 3) is None
    assert (await fetch_one(pool, "SELECT attempts FROM ingest_task WHERE id=%s", (s.task_id,)))[
        0
    ] == 3


@pytest.mark.parametrize("status", ["SUCCEEDED", "FAILED"])
async def test_claim_skips_tasks_already_finished(pool, repo, status: str) -> None:
    s = await seed(pool, task_status=status)
    assert await repo.claim_task(s.task_id, 3) is None
    # 被跳过的任务一行都不能被改
    assert (
        await fetch_one(pool, "SELECT status, attempts FROM ingest_task WHERE id=%s", (s.task_id,))
    ) == (status, 0)


async def test_claim_of_unknown_task_returns_none(repo) -> None:
    assert await repo.claim_task(999_999, 3) is None


async def test_started_at_is_set_once_and_kept_on_later_attempts(pool, repo) -> None:
    s = await seed(pool)
    await repo.claim_task(s.task_id, 3)
    first = (await fetch_one(pool, "SELECT started_at FROM ingest_task WHERE id=%s", (s.task_id,)))[
        0
    ]
    await repo.claim_task(s.task_id, 3)
    assert (await fetch_one(pool, "SELECT started_at FROM ingest_task WHERE id=%s", (s.task_id,)))[
        0
    ] == first


async def test_two_concurrent_claims_at_the_last_attempt_only_one_wins(pool, repo) -> None:
    import asyncio

    s = await seed(pool, task_status="PROCESSING", attempts=2)
    results = await asyncio.gather(*[repo.claim_task(s.task_id, 3) for _ in range(5)])
    assert sum(r is not None for r in results) == 1


# ===========================================================================
# 文档状态：PENDING → PROCESSING（5.7）
# ===========================================================================


@pytest.mark.parametrize(
    ("status", "expected"),
    [("PENDING", True), ("PROCESSING", True), ("READY", False), ("FAILED", False)],
)
async def test_start_document_only_from_pending_or_processing(
    pool, repo, status: str, expected: bool
) -> None:
    s = await seed(pool, doc_status=status)
    assert await repo.start_document(s.doc_id) is expected
    after = (await fetch_one(pool, "SELECT status FROM document WHERE id=%s", (s.doc_id,)))[0]
    assert after == ("PROCESSING" if expected else status)


async def test_start_document_ignores_deleted_documents(pool, repo) -> None:
    s = await seed(pool, deleted=True)
    assert await repo.start_document(s.doc_id) is False


async def test_load_document(pool, repo) -> None:
    s = await seed(
        pool,
        file_name="部署手册.pdf",
        file_type="pdf",
        storage_path="3/x.pdf",
        file_hash="a" * 64,
        file_size=123,
    )
    doc = await repo.load_document(s.doc_id)
    assert (
        doc.file_name,
        doc.file_type,
        doc.storage_path,
        doc.file_hash,
        doc.file_size,
        doc.kb_id,
    ) == (
        "部署手册.pdf",
        "pdf",
        "3/x.pdf",
        "a" * 64,
        123,
        s.kb_id,
    )
    assert await repo.load_document(999_999) is None


# ===========================================================================
# index / reindex：原子替换与幂等（5.6、7.1）
# ===========================================================================


async def prepared(pool, repo, **seed_kwargs):
    s = await seed(pool, **seed_kwargs)
    await repo.claim_task(s.task_id, 3)
    await repo.start_document(s.doc_id)
    return s


async def test_replace_chunks_writes_everything_in_one_go(pool, repo) -> None:
    s = await prepared(pool, repo)
    assert (
        await repo.replace_chunks(task_id=s.task_id, doc_id=s.doc_id, kb_id=s.kb_id, rows=rows(3))
        is True
    )

    assert (
        await fetch_one(
            pool, "SELECT status, chunk_count, error_msg FROM document WHERE id=%s", (s.doc_id,)
        )
    ) == ("READY", 3, None)
    assert (
        await fetch_one(
            pool,
            "SELECT status, finished_at IS NOT NULL FROM ingest_task WHERE id=%s",
            (s.task_id,),
        )
    ) == ("SUCCEEDED", True)
    saved = await fetch_all(
        pool,
        "SELECT chunk_index, content, heading_path, page_no, char_count, "
        "vector_dims(embedding), kb_id FROM chunk WHERE doc_id=%s ORDER BY chunk_index",
        (s.doc_id,),
    )
    assert [r[0] for r in saved] == [0, 1, 2]
    assert saved[1] == (1, "手册\n内容1", "手册", 2, len("手册\n内容1"), 1024, s.kb_id)


async def test_tsv_is_written_from_tokens(pool, repo) -> None:
    s = await prepared(pool, repo)
    await repo.replace_chunks(
        task_id=s.task_id, doc_id=s.doc_id, kb_id=s.kb_id, rows=rows(1, text="数据库")
    )
    hit = await fetch_one(
        pool,
        "SELECT count(*) FROM chunk WHERE doc_id=%s AND tsv @@ plainto_tsquery('simple', %s)",
        (s.doc_id, "数据库0"),
    )
    assert hit[0] == 1


async def test_replacing_twice_leaves_exactly_the_latest_chunks(pool, repo) -> None:
    # reindex：旧 chunk 被换掉，不留重复；(doc_id, chunk_index) 唯一约束也不会冲突
    s = await prepared(pool, repo)
    await repo.replace_chunks(
        task_id=s.task_id, doc_id=s.doc_id, kb_id=s.kb_id, rows=rows(5, text="旧")
    )

    # Java 侧的 reindex：文档与新任务回到 PENDING
    async with pool.connection() as conn:
        await conn.execute("UPDATE document SET status='PENDING' WHERE id=%s", (s.doc_id,))
    t2 = await insert_task(pool, action="reindex", kb_id=s.kb_id, doc_id=s.doc_id)
    await repo.claim_task(t2, 3)
    await repo.start_document(s.doc_id)
    await repo.replace_chunks(task_id=t2, doc_id=s.doc_id, kb_id=s.kb_id, rows=rows(2, text="新"))

    saved = await fetch_all(
        pool,
        "SELECT chunk_index, content FROM chunk WHERE doc_id=%s ORDER BY chunk_index",
        (s.doc_id,),
    )
    assert saved == [(0, "手册\n新0"), (1, "手册\n新1")]
    assert (await fetch_one(pool, "SELECT chunk_count FROM document WHERE id=%s", (s.doc_id,)))[
        0
    ] == 2


async def test_guard_refuses_when_document_is_no_longer_processing(pool, repo) -> None:
    # 另一个 Worker 已经完成（READY）：后到的这个什么都不能写，旧数据保持原样
    s = await prepared(pool, repo)
    await repo.replace_chunks(
        task_id=s.task_id, doc_id=s.doc_id, kb_id=s.kb_id, rows=rows(3, text="先到")
    )
    before = await fetch_all(
        pool, "SELECT chunk_index, content FROM chunk WHERE doc_id=%s ORDER BY 1", (s.doc_id,)
    )

    assert (
        await repo.replace_chunks(
            task_id=s.task_id, doc_id=s.doc_id, kb_id=s.kb_id, rows=rows(9, text="后到")
        )
        is False
    )

    assert (
        await fetch_all(
            pool, "SELECT chunk_index, content FROM chunk WHERE doc_id=%s ORDER BY 1", (s.doc_id,)
        )
        == before
    )
    assert (await fetch_one(pool, "SELECT chunk_count FROM document WHERE id=%s", (s.doc_id,)))[
        0
    ] == 3


async def test_guard_refuses_deleted_documents(pool, repo) -> None:
    s = await prepared(pool, repo)
    async with pool.connection() as conn:
        await conn.execute("UPDATE document SET deleted=true WHERE id=%s", (s.doc_id,))
    assert (
        await repo.replace_chunks(task_id=s.task_id, doc_id=s.doc_id, kb_id=s.kb_id, rows=rows(2))
        is False
    )
    assert (await fetch_one(pool, "SELECT count(*) FROM chunk WHERE doc_id=%s", (s.doc_id,)))[
        0
    ] == 0


async def test_failure_midway_rolls_everything_back(pool, repo) -> None:
    # 先有一份旧数据，再让新数据在写到一半时违反唯一约束（重复的 chunk_index）
    s = await prepared(pool, repo)
    await repo.replace_chunks(
        task_id=s.task_id, doc_id=s.doc_id, kb_id=s.kb_id, rows=rows(3, text="旧")
    )
    async with pool.connection() as conn:
        await conn.execute("UPDATE document SET status='PROCESSING' WHERE id=%s", (s.doc_id,))
        await conn.execute(
            "UPDATE ingest_task SET status='PROCESSING', finished_at=NULL WHERE id=%s", (s.task_id,)
        )

    bad = rows(2, text="新") + rows(1, text="重复", start=1)  # chunk_index 0, 1, 1
    with pytest.raises(Exception, match="uk_chunk_doc_index|duplicate"):
        await repo.replace_chunks(task_id=s.task_id, doc_id=s.doc_id, kb_id=s.kb_id, rows=bad)

    # 旧 chunk 一个不少、没有新 chunk 混入；文档和任务状态也没有被改成"完成"
    assert await fetch_all(
        pool, "SELECT content FROM chunk WHERE doc_id=%s ORDER BY chunk_index", (s.doc_id,)
    ) == [("手册\n旧0",), ("手册\n旧1",), ("手册\n旧2",)]
    assert (
        await fetch_one(pool, "SELECT status, chunk_count FROM document WHERE id=%s", (s.doc_id,))
    ) == ("PROCESSING", 3)
    assert (await fetch_one(pool, "SELECT status FROM ingest_task WHERE id=%s", (s.task_id,)))[
        0
    ] == "PROCESSING"


async def test_two_workers_finishing_the_same_document_never_duplicate_chunks(pool, repo) -> None:
    import asyncio

    s = await prepared(pool, repo)
    results = await asyncio.gather(
        *[
            repo.replace_chunks(
                task_id=s.task_id, doc_id=s.doc_id, kb_id=s.kb_id, rows=rows(4, text=f"w{i}-")
            )
            for i in range(4)
        ],
        return_exceptions=True,
    )
    assert [r for r in results if isinstance(r, Exception)] == []
    assert sum(r is True for r in results) == 1  # 只有一个写入成功，其余被守卫挡下
    assert (
        await fetch_one(
            pool,
            "SELECT count(*), count(DISTINCT chunk_index) FROM chunk WHERE doc_id=%s",
            (s.doc_id,),
        )
    ) == (4, 4)


async def test_empty_document_can_be_marked_ready_with_no_chunks(pool, repo) -> None:
    s = await prepared(pool, repo)
    assert (
        await repo.replace_chunks(task_id=s.task_id, doc_id=s.doc_id, kb_id=s.kb_id, rows=[])
        is True
    )
    assert (
        await fetch_one(pool, "SELECT status, chunk_count FROM document WHERE id=%s", (s.doc_id,))
    ) == ("READY", 0)


# ===========================================================================
# 删除类任务：重复执行无副作用
# ===========================================================================


async def test_delete_doc_removes_only_that_documents_chunks_and_is_repeatable(pool, repo) -> None:
    a = await prepared(pool, repo, kb_name="A")
    await repo.replace_chunks(task_id=a.task_id, doc_id=a.doc_id, kb_id=a.kb_id, rows=rows(3))
    b = await prepared(pool, repo, kb_name="B", username="u2")
    await repo.replace_chunks(task_id=b.task_id, doc_id=b.doc_id, kb_id=b.kb_id, rows=rows(2))

    d = await seed(pool, action="delete_doc", kb_id=a.kb_id)  # 新文档+任务，仅为拿到 delete 任务行
    t = await insert_task(
        pool, action="delete_doc", kb_id=a.kb_id, doc_id=a.doc_id, status="PROCESSING"
    )
    assert await repo.delete_doc_chunks(task_id=t, doc_id=a.doc_id) == 3
    assert await repo.delete_doc_chunks(task_id=t, doc_id=a.doc_id) == 0  # 重复执行：不报错，不再删
    assert (await fetch_one(pool, "SELECT count(*) FROM chunk WHERE doc_id=%s", (b.doc_id,)))[
        0
    ] == 2  # 别的文档不受影响
    assert (await fetch_one(pool, "SELECT status FROM ingest_task WHERE id=%s", (t,)))[
        0
    ] == "SUCCEEDED"
    del d


async def test_delete_kb_removes_all_chunks_of_that_kb_only(pool, repo) -> None:
    a = await prepared(pool, repo, kb_name="A")
    await repo.replace_chunks(task_id=a.task_id, doc_id=a.doc_id, kb_id=a.kb_id, rows=rows(3))
    a2 = await seed(pool, kb_id=a.kb_id, storage_path="1/other.md", file_hash="1" * 64)
    await repo.claim_task(a2.task_id, 3)
    await repo.start_document(a2.doc_id)
    await repo.replace_chunks(task_id=a2.task_id, doc_id=a2.doc_id, kb_id=a.kb_id, rows=rows(2))
    b = await prepared(pool, repo, kb_name="B", username="u2")
    await repo.replace_chunks(task_id=b.task_id, doc_id=b.doc_id, kb_id=b.kb_id, rows=rows(4))

    t = await insert_task(pool, action="delete_kb", kb_id=a.kb_id, status="PROCESSING")
    assert await repo.delete_kb_chunks(task_id=t, kb_id=a.kb_id) == 5
    assert await repo.delete_kb_chunks(task_id=t, kb_id=a.kb_id) == 0
    assert (await fetch_one(pool, "SELECT count(*) FROM chunk WHERE kb_id=%s", (b.kb_id,)))[0] == 4


# ===========================================================================
# 失败
# ===========================================================================


async def test_fail_marks_task_and_processing_document_failed(pool, repo) -> None:
    s = await prepared(pool, repo)
    await repo.fail(task_id=s.task_id, doc_id=s.doc_id, error_msg="向量化服务不可用")
    assert (
        await fetch_one(
            pool,
            "SELECT status, error_msg, finished_at IS NOT NULL FROM ingest_task WHERE id=%s",
            (s.task_id,),
        )
    ) == ("FAILED", "向量化服务不可用", True)
    assert (
        await fetch_one(pool, "SELECT status, error_msg FROM document WHERE id=%s", (s.doc_id,))
    ) == ("FAILED", "向量化服务不可用")


async def test_fail_exhausted_reports_whether_it_closed_the_task_out(pool, repo) -> None:
    s = await seed(pool, task_status="PROCESSING", attempts=3, doc_status="PROCESSING")
    # 刚更新过：可能仍在处理，不动
    assert await repo.fail_exhausted(s.task_id, 3, 600) is False
    assert (await fetch_one(pool, "SELECT status FROM ingest_task WHERE id=%s", (s.task_id,)))[
        0
    ] == "PROCESSING"
    await make_task_stale(pool, s.task_id, seconds=3600)
    # 次数还没用尽：不动
    assert await repo.fail_exhausted(s.task_id, 4, 600) is False
    # 距离上次更新不到所给的时间：不动
    assert await repo.fail_exhausted(s.task_id, 3, 7200) is False
    assert await repo.fail_exhausted(s.task_id, 3, 600) is True
    # 已经收尾：再调用什么也不做
    assert await repo.fail_exhausted(s.task_id, 3, 600) is False


async def test_fail_exhausted_closes_the_task_and_document_in_one_go(pool, repo) -> None:
    s = await seed(pool, task_status="PROCESSING", attempts=3, doc_status="PROCESSING")
    await make_task_stale(pool, s.task_id)
    assert await repo.fail_exhausted(s.task_id, 3, 600)
    task = await fetch_one(
        pool, "SELECT status, error_msg, finished_at FROM ingest_task WHERE id=%s", (s.task_id,)
    )
    doc = await fetch_one(pool, "SELECT status, error_msg FROM document WHERE id=%s", (s.doc_id,))
    assert task[0] == "FAILED" and task[1] == "处理多次中断，已放弃" and task[2] is not None
    assert doc == ("FAILED", "处理多次中断，已放弃")


async def test_fail_exhausted_ignores_unknown_and_pending_tasks(pool, repo) -> None:
    assert await repo.fail_exhausted(999_999, 3, 0) is False
    s = await seed(pool, task_status="PENDING", attempts=0)
    await make_task_stale(pool, s.task_id)
    assert await repo.fail_exhausted(s.task_id, 3, 0) is False


async def test_fail_does_not_touch_a_document_that_is_not_processing(pool, repo) -> None:
    s = await prepared(pool, repo)
    await repo.replace_chunks(
        task_id=s.task_id, doc_id=s.doc_id, kb_id=s.kb_id, rows=rows(2)
    )  # 文档 READY
    async with pool.connection() as conn:
        await conn.execute("UPDATE ingest_task SET status='PROCESSING' WHERE id=%s", (s.task_id,))
    await repo.fail(task_id=s.task_id, doc_id=s.doc_id, error_msg="迟到的失败")
    assert (
        await fetch_one(pool, "SELECT status, chunk_count FROM document WHERE id=%s", (s.doc_id,))
    ) == ("READY", 2)


async def test_failed_reindex_keeps_old_chunks_but_document_is_not_searchable(pool, repo) -> None:
    s = await prepared(pool, repo)
    await repo.replace_chunks(
        task_id=s.task_id, doc_id=s.doc_id, kb_id=s.kb_id, rows=rows(3, text="旧")
    )
    async with pool.connection() as conn:
        await conn.execute("UPDATE document SET status='PROCESSING' WHERE id=%s", (s.doc_id,))
        await conn.execute("UPDATE ingest_task SET status='PROCESSING' WHERE id=%s", (s.task_id,))
    await repo.fail(task_id=s.task_id, doc_id=s.doc_id, error_msg="解析失败")
    assert (await fetch_one(pool, "SELECT count(*) FROM chunk WHERE doc_id=%s", (s.doc_id,)))[
        0
    ] == 3  # 旧数据没被破坏
    assert (await fetch_one(pool, "SELECT status FROM document WHERE id=%s", (s.doc_id,)))[
        0
    ] == "FAILED"  # 检索要求 READY


async def test_fail_without_document_for_delete_kb_task(pool, repo) -> None:
    s = await seed(pool, action="delete_kb", task_status="PROCESSING")
    await repo.fail(task_id=s.task_id, doc_id=None, error_msg="x")
    assert (await fetch_one(pool, "SELECT status FROM ingest_task WHERE id=%s", (s.task_id,)))[
        0
    ] == "FAILED"


async def test_error_message_is_truncated(pool, repo) -> None:
    s = await prepared(pool, repo)
    await repo.fail(task_id=s.task_id, doc_id=s.doc_id, error_msg="错" * 5000)
    msg = (await fetch_one(pool, "SELECT error_msg FROM ingest_task WHERE id=%s", (s.task_id,)))[0]
    assert len(msg) == 500 and msg.endswith("…")


# ===========================================================================
# 写权限边界（第 4 节）：静态锁定本文件里的所有写库语句
# ===========================================================================

ALLOWED_WRITES = {
    "chunk": None,  # 全部列
    "ingest_task": {"status", "attempts", "started_at", "finished_at", "error_msg"},
    "document": {"status", "chunk_count", "error_msg"},
}


def _sql_statements() -> list[str]:
    """用 ast 提取仓储层里真正的 SQL 字符串字面量。

    不能直接对源码文本做正则：注释和文档字符串里会出现 "UPDATE 会锁住文档行" 这样的说明文字，
    被误当成语句；而将来有人加了说明文字也不应该让边界测试误报。
    """
    path = Path(__file__).parents[1] / "app" / "ingest" / "repository.py"
    tree = ast.parse(path.read_text(encoding="utf-8"))

    docstrings: set[int] = set()
    for node in ast.walk(tree):
        if isinstance(node, ast.Module | ast.ClassDef | ast.FunctionDef | ast.AsyncFunctionDef):
            first = node.body[0] if node.body else None
            if isinstance(first, ast.Expr) and isinstance(first.value, ast.Constant):
                docstrings.add(id(first.value))

    statements = []
    for node in ast.walk(tree):
        if (
            isinstance(node, ast.Constant)
            and isinstance(node.value, str)
            and id(node) not in docstrings
        ):
            if re.match(r"\s*(UPDATE|INSERT|DELETE|SELECT)\b", node.value):
                statements.append(node.value)
    return statements


def test_the_ast_extraction_finds_the_statements_and_ignores_prose() -> None:
    statements = _sql_statements()
    assert len(statements) >= 8  # 提取到了仓储层的 SQL，不是空列表（空列表会让下面的边界测试恒真）
    assert not any("会锁住文档行" in st for st in statements)


def test_repository_only_writes_to_allowed_tables() -> None:
    written = set()
    for st in _sql_statements():
        written |= set(re.findall(r"\b(?:UPDATE|INSERT INTO|DELETE FROM)\s+(\w+)", st))
    assert written <= set(ALLOWED_WRITES), f"出现了不允许写入的表：{written - set(ALLOWED_WRITES)}"
    assert written == set(ALLOWED_WRITES)  # 三张表都确实有写入，没有遗漏


def test_repository_only_updates_allowed_columns() -> None:
    seen_updates = 0
    for st in _sql_statements():
        match = re.match(r"\s*UPDATE\s+(\w+)\s+SET\s+(.*?)\s+WHERE", st, re.DOTALL)
        if not match:
            continue
        table, set_clause = match.groups()
        seen_updates += 1
        # 只取赋值左边的列名："status = 'READY', chunk_count = %s" → {status, chunk_count}
        columns = set(re.findall(r"(?:^|,)\s*(\w+)\s*=", set_clause))
        assert columns <= ALLOWED_WRITES[table], (
            f"{table} 的 UPDATE 写了不允许的列：{columns - ALLOWED_WRITES[table]}"
        )
    assert seen_updates >= 5  # 确实检查到了 UPDATE 语句


def test_repository_never_deletes_from_business_tables() -> None:
    deleted = {t for st in _sql_statements() for t in re.findall(r"DELETE FROM\s+(\w+)", st)}
    assert deleted == {"chunk"}


def test_repository_sql_is_fully_parameterized() -> None:
    # SQL 字符串里不应出现被格式化进去的值：全部通过 %s 参数传递
    path = Path(__file__).parents[1] / "app" / "ingest" / "repository.py"
    tree = ast.parse(path.read_text(encoding="utf-8"))
    for node in ast.walk(tree):
        if isinstance(node, ast.JoinedStr):  # f-string
            rendered = ast.unparse(node)
            assert not re.search(r"\b(UPDATE|INSERT|DELETE|SELECT)\b", rendered), (
                f"SQL 使用了 f-string：{rendered[:60]}"
            )
