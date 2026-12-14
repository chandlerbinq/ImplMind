"""用受限的数据库角色 implmind_ai 把 Python 的全部数据库操作跑一遍（docs/adr/0014）。

其余需要数据库的测试用测试容器的账号连接，关心的是业务逻辑；这里证明收紧权限之后，
Python 自己的 SQL（入库、重新入库、删除、失败收尾、检索）仍然都能执行，同时角色拿不到不该有的东西。
角色和授权来自 Java 的 Flyway 脚本 V2__ai_role.sql，由 conftest 随其他迁移一起执行。
"""

from collections.abc import AsyncIterator

import psycopg
import pytest
import pytest_asyncio
from psycopg import sql
from psycopg.errors import InsufficientPrivilege
from psycopg_pool import AsyncConnectionPool
from pydantic import SecretStr

from app.core.config import Settings
from app.core.db import create_pool
from app.ingest.chunker import Chunk
from app.ingest.repository import ChunkRow, IngestRepository
from app.retrieval.search import VectorSearch, check_pgvector_version
from tests.db_helpers import fetch_all, fetch_one, insert_task, make_task_stale, seed
from tests.fakes import mixed_vector

ROLE = "implmind_ai"
ROLE_PASSWORD = "role-test-only-password-0123456789"
VEC = mixed_vector({0: 1})


def rows(n: int, *, text: str = "内容") -> list[ChunkRow]:
    return [
        ChunkRow(
            Chunk(i, f"手册\n{text}{i}", "手册", i + 1, len(f"手册\n{text}{i}")),
            VEC,
            f"手册 {text}{i}",
        )
        for i in range(n)
    ]


@pytest.fixture(scope="session")
def role_can_log_in(pg_container) -> None:
    """Java 启动时会同步口令；测试里由超级用户代做这一步。"""
    with psycopg.connect(pg_container.conninfo, autocommit=True) as conn:
        conn.execute(
            sql.SQL("ALTER ROLE {} LOGIN PASSWORD {}").format(
                sql.Identifier(ROLE), sql.Literal(ROLE_PASSWORD)
            )
        )


@pytest.fixture
def role_settings(pg_settings: Settings, role_can_log_in: None) -> Settings:
    return pg_settings.model_copy(
        update={"ai_db_user": ROLE, "ai_db_password": SecretStr(ROLE_PASSWORD)}
    )


@pytest_asyncio.fixture
async def role_pool(role_settings: Settings) -> AsyncIterator[AsyncConnectionPool]:
    pool = await create_pool(role_settings, min_size=1, max_size=4)
    try:
        yield pool
    finally:
        await pool.close()


@pytest.fixture
def repo(role_pool: AsyncConnectionPool) -> IngestRepository:
    return IngestRepository(role_pool)


# `pool` 是测试容器的账号（超级用户），用来造数据和核对结果；`role_pool` 才是被测的服务账号。


async def test_the_service_pool_connects_as_the_restricted_role(
    role_pool: AsyncConnectionPool,
) -> None:
    user, is_super, can_create_role = await fetch_one(
        role_pool,
        "SELECT current_user, r.rolsuper, r.rolcreaterole FROM pg_roles r "
        "WHERE r.rolname = current_user",
    )
    assert (user, is_super, can_create_role) == (ROLE, False, False)


async def test_the_default_connection_uses_the_service_account_not_the_owner(
    role_settings: Settings,
) -> None:
    from psycopg.conninfo import conninfo_to_dict

    from app.core.db import build_conninfo

    assert conninfo_to_dict(build_conninfo(role_settings))["user"] == ROLE


# ------------------------------------------------------------------ 入库


async def test_a_document_can_be_ingested_and_reingested(
    pool: AsyncConnectionPool, repo: IngestRepository
) -> None:
    s = await seed(pool)

    task = await repo.claim_task(s.task_id, 3)
    assert task is not None and task.attempts == 1
    assert await repo.start_document(s.doc_id) is True
    document = await repo.load_document(s.doc_id)
    assert document is not None and document.status == "PROCESSING"
    assert await repo.replace_chunks(
        task_id=s.task_id, doc_id=s.doc_id, kb_id=s.kb_id, rows=rows(2)
    )

    status, count, error = await fetch_one(
        pool, "SELECT status, chunk_count, error_msg FROM document WHERE id=%s", (s.doc_id,)
    )
    assert (status, count, error) == ("READY", 2, None)
    assert (await fetch_one(pool, "SELECT status FROM ingest_task WHERE id=%s", (s.task_id,)))[
        0
    ] == "SUCCEEDED"
    assert (await fetch_one(pool, "SELECT count(*) FROM chunk WHERE doc_id=%s", (s.doc_id,)))[
        0
    ] == 2

    # 重新入库：Java 把文档置回 PENDING 并写一个 reindex 任务；先删旧切片再写新的
    async with pool.connection() as conn:
        await conn.execute("UPDATE document SET status = 'PENDING' WHERE id = %s", (s.doc_id,))
    again = await insert_task(pool, action="reindex", kb_id=s.kb_id, doc_id=s.doc_id)
    assert await repo.claim_task(again, 3) is not None
    assert await repo.start_document(s.doc_id) is True
    assert await repo.replace_chunks(
        task_id=again, doc_id=s.doc_id, kb_id=s.kb_id, rows=rows(3, text="新")
    )
    contents = [
        r[0]
        for r in await fetch_all(
            pool, "SELECT content FROM chunk WHERE doc_id=%s ORDER BY chunk_index", (s.doc_id,)
        )
    ]
    assert contents == ["手册\n新0", "手册\n新1", "手册\n新2"]


async def test_chunks_can_be_deleted_by_document_and_by_knowledge_base(
    pool: AsyncConnectionPool, repo: IngestRepository
) -> None:
    s = await seed(pool, doc_status="PROCESSING")
    claimed = await repo.claim_task(s.task_id, 3)
    assert claimed is not None
    await repo.replace_chunks(task_id=s.task_id, doc_id=s.doc_id, kb_id=s.kb_id, rows=rows(2))

    delete_doc = await insert_task(pool, action="delete_doc", kb_id=s.kb_id, doc_id=s.doc_id)
    await repo.claim_task(delete_doc, 3)
    assert await repo.delete_doc_chunks(task_id=delete_doc, doc_id=s.doc_id) == 2

    other = await seed(pool, doc_status="PROCESSING", kb_id=s.kb_id)
    await repo.claim_task(other.task_id, 3)
    await repo.replace_chunks(
        task_id=other.task_id, doc_id=other.doc_id, kb_id=s.kb_id, rows=rows(1)
    )
    delete_kb = await insert_task(pool, action="delete_kb", kb_id=s.kb_id)
    await repo.claim_task(delete_kb, 3)
    assert await repo.delete_kb_chunks(task_id=delete_kb, kb_id=s.kb_id) == 1

    assert (await fetch_one(pool, "SELECT count(*) FROM chunk"))[0] == 0
    statuses = [
        r[0]
        for r in await fetch_all(
            pool,
            "SELECT status FROM ingest_task WHERE id = ANY(%s) ORDER BY id",
            ([delete_doc, delete_kb],),
        )
    ]
    assert statuses == ["SUCCEEDED", "SUCCEEDED"]


async def test_failures_are_recorded_for_the_task_and_the_document(
    pool: AsyncConnectionPool, repo: IngestRepository
) -> None:
    s = await seed(pool, doc_status="PROCESSING", task_status="PROCESSING", attempts=1)

    await repo.fail(task_id=s.task_id, doc_id=s.doc_id, error_msg="解析失败")

    assert await fetch_one(
        pool, "SELECT status, error_msg FROM ingest_task WHERE id=%s", (s.task_id,)
    ) == (
        "FAILED",
        "解析失败",
    )
    assert await fetch_one(
        pool, "SELECT status, error_msg FROM document WHERE id=%s", (s.doc_id,)
    ) == (
        "FAILED",
        "解析失败",
    )


async def test_a_task_that_ran_out_of_attempts_is_closed_out(
    pool: AsyncConnectionPool, repo: IngestRepository
) -> None:
    s = await seed(pool, doc_status="PROCESSING", task_status="PROCESSING", attempts=3)
    await make_task_stale(pool, s.task_id)

    assert await repo.fail_exhausted(s.task_id, 3, 60) is True

    assert (await fetch_one(pool, "SELECT status FROM ingest_task WHERE id=%s", (s.task_id,)))[
        0
    ] == "FAILED"
    assert (await fetch_one(pool, "SELECT status FROM document WHERE id=%s", (s.doc_id,)))[
        0
    ] == "FAILED"


# ------------------------------------------------------------------ 检索


async def test_retrieval_works_with_the_restricted_role(
    pool: AsyncConnectionPool, role_pool: AsyncConnectionPool, repo: IngestRepository
) -> None:
    s = await seed(pool, doc_status="PROCESSING", file_name="部署手册.pdf")
    await repo.claim_task(s.task_id, 3)
    await repo.replace_chunks(task_id=s.task_id, doc_id=s.doc_id, kb_id=s.kb_id, rows=rows(2))

    assert (await check_pgvector_version(role_pool)).startswith("0.")
    found = await VectorSearch(role_pool).search(VEC, [s.kb_id], 5)

    assert len(found) == 2
    assert {c.doc_name for c in found} == {"部署手册.pdf"}


# ------------------------------------------------------------------ 拒绝


@pytest.mark.parametrize(
    "statement",
    [
        "SELECT * FROM sys_user",
        "SELECT * FROM kb_member",
        "SELECT * FROM conversation",
        "SELECT * FROM message",
        "SELECT * FROM feedback",
        "UPDATE knowledge_base SET deleted = true",
        "UPDATE document SET deleted = true",
        "UPDATE document SET file_hash = 'x'",
        "UPDATE ingest_task SET published_at = now()",
        "UPDATE chunk SET content = 'x'",
        "DELETE FROM document",
        "DELETE FROM ingest_task",
        "INSERT INTO ingest_task (kb_id, action) VALUES (1, 'index')",
        "TRUNCATE chunk",
        "CREATE TABLE evil (id int)",
        "DROP TABLE chunk",
    ],
)
async def test_the_role_cannot_do_what_the_service_never_needs(
    role_pool: AsyncConnectionPool, statement: str
) -> None:
    async with role_pool.connection() as conn:
        with pytest.raises(InsufficientPrivilege):
            await conn.execute(statement)
