"""测试造数据：直接往真实 PostgreSQL 里写用户、知识库、文档、任务，模拟 Java 侧的行为。

这些写入在测试里完成，不属于被审查的 Python 写权限边界（生产中这些表只由 Java 写）。
"""

import itertools
from dataclasses import dataclass

from pgvector import Vector
from psycopg_pool import AsyncConnectionPool

_counter = itertools.count(1)
_hashes = (f"{n:064x}" for n in _counter)


@dataclass
class Seeded:
    user_id: int
    kb_id: int
    doc_id: int
    task_id: int


async def seed(
    pool: AsyncConnectionPool,
    *,
    action: str = "index",
    file_type: str = "md",
    file_name: str = "手册.md",
    storage_path: str = "1/abc.md",
    file_hash: str | None = None,
    file_size: int = 10,
    doc_status: str = "PENDING",
    task_status: str = "PENDING",
    attempts: int = 0,
    deleted: bool = False,
    username: str = "tester",
    kb_name: str = "kb",
    kb_id: int | None = None,
) -> Seeded:
    file_hash = file_hash or next(_hashes)  # 同库同哈希受唯一约束限制，默认每次生成不同的
    async with pool.connection() as conn:
        if kb_id is None:
            user_id = (
                await (
                    await conn.execute(
                        "INSERT INTO sys_user (username, password_hash, display_name) "
                        "VALUES (%s, 'x', %s) "
                        "ON CONFLICT (username) DO UPDATE SET username = EXCLUDED.username "
                        "RETURNING id",
                        (username, username),
                    )
                ).fetchone()
            )[0]
            kb_id = (
                await (
                    await conn.execute(
                        "INSERT INTO knowledge_base (name, created_by) "
                        "VALUES (%s, %s) RETURNING id",
                        (kb_name, user_id),
                    )
                ).fetchone()
            )[0]
        else:
            user_id = (
                await (
                    await conn.execute(
                        "SELECT created_by FROM knowledge_base WHERE id = %s", (kb_id,)
                    )
                ).fetchone()
            )[0]

        doc_id = (
            await (
                await conn.execute(
                    "INSERT INTO document (kb_id, file_name, file_type, file_size, file_hash, "
                    "storage_path, status, uploaded_by, deleted) "
                    "VALUES (%s, %s, %s, %s, %s, %s, %s, %s, %s) RETURNING id",
                    (
                        kb_id,
                        file_name,
                        file_type,
                        file_size,
                        file_hash,
                        storage_path,
                        doc_status,
                        user_id,
                        deleted,
                    ),
                )
            ).fetchone()
        )[0]
        task_id = (
            await (
                await conn.execute(
                    "INSERT INTO ingest_task (doc_id, kb_id, action, status, attempts) "
                    "VALUES (%s, %s, %s, %s, %s) RETURNING id",
                    (
                        None if action == "delete_kb" else doc_id,
                        kb_id,
                        action,
                        task_status,
                        attempts,
                    ),
                )
            ).fetchone()
        )[0]
    return Seeded(user_id, kb_id, doc_id, task_id)


async def fetch_one(pool: AsyncConnectionPool, sql: str, params: tuple = ()):
    async with pool.connection() as conn:
        return await (await conn.execute(sql, params)).fetchone()


async def fetch_all(pool: AsyncConnectionPool, sql: str, params: tuple = ()):
    async with pool.connection() as conn:
        return await (await conn.execute(sql, params)).fetchall()


async def insert_task(
    pool: AsyncConnectionPool,
    *,
    action: str,
    kb_id: int,
    doc_id: int | None = None,
    status: str = "PENDING",
) -> int:
    """为已有的文档/知识库再建一个任务（如 reindex、delete_doc、delete_kb）。"""
    async with pool.connection() as conn:
        cur = await conn.execute(
            "INSERT INTO ingest_task (doc_id, kb_id, action, status) "
            "VALUES (%s, %s, %s, %s) RETURNING id",
            (doc_id, kb_id, action, status),
        )
        return (await cur.fetchone())[0]


async def add_chunk(
    pool: AsyncConnectionPool,
    *,
    doc_id: int,
    kb_id: int,
    vector: list[float],
    index: int = 0,
    content: str = "内容",
    heading_path: str | None = None,
    page_no: int | None = None,
) -> int:
    """直接写入一个切片（绕过入库流程），用于检索测试造数据。"""
    async with pool.connection() as conn:
        cur = await conn.execute(
            "INSERT INTO chunk (doc_id, kb_id, chunk_index, content, heading_path, page_no, "
            "char_count, embedding) VALUES (%s, %s, %s, %s, %s, %s, %s, %s) RETURNING id",
            (doc_id, kb_id, index, content, heading_path, page_no, len(content), Vector(vector)),
        )
        return (await cur.fetchone())[0]


async def make_task_stale(pool: AsyncConnectionPool, task_id: int, seconds: float = 3600) -> None:
    """把任务的 updated_at 改到 seconds 秒之前。触发器每次更新都会刷新它，所以先停用。"""
    async with pool.connection() as conn:
        await conn.execute("ALTER TABLE ingest_task DISABLE TRIGGER USER")
        await conn.execute(
            "UPDATE ingest_task SET updated_at = now() - make_interval(secs => %s) WHERE id = %s",
            (seconds, task_id),
        )
        await conn.execute("ALTER TABLE ingest_task ENABLE TRIGGER USER")
