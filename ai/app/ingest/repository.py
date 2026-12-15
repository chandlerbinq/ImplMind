"""入库用到的全部数据库读写。

写权限边界（ARCHITECTURE.md 第 4 节）：Python 只写
  - chunk：插入和删除（从不更新：重新入库是先删后插）
  - ingest_task：status、attempts、started_at、finished_at、error_msg
  - document：status、chunk_count、error_msg
其余表只读或根本读不到。所有写库的 SQL 都集中在本文件，便于审查；
tests/test_ingest_repository.py 里有一个静态测试把这条边界锁住。
数据库角色 implmind_ai 在数据库一侧强制同一条边界：由 Java 侧的 Flyway 脚本
V2__ai_role.sql 创建并授权（docs/adr/0014-python-database-role.md），
tests/test_ai_role.py 用这个角色把本文件的全部操作跑一遍。

所有 SQL 都参数化。状态更新全部带 WHERE status = 原状态 的条件（5.7），这让重复投递、重复消费、
多个 Worker 并发时的结果是确定的，而不是互相覆盖。
"""

import logging
from dataclasses import dataclass

from pgvector import Vector
from psycopg.rows import dict_row
from psycopg_pool import AsyncConnectionPool

from app.ingest.chunker import Chunk

logger = logging.getLogger(__name__)

# error_msg 会展示给用户，也要控制长度
MAX_ERROR_LENGTH = 500


@dataclass(frozen=True)
class TaskInfo:
    """被认领的任务。以数据库里的值为准，不信任 Stream 消息里的同名字段。"""

    id: int
    doc_id: int | None
    kb_id: int
    action: str
    attempts: int  # 认领之后的值：第一次处理时为 1


@dataclass(frozen=True)
class DocumentInfo:
    id: int
    kb_id: int
    file_name: str
    file_type: str
    file_size: int
    file_hash: str
    storage_path: str
    status: str
    deleted: bool


@dataclass(frozen=True)
class ChunkRow:
    chunk: Chunk
    embedding: list[float]
    tokens: str  # jieba 分词后以空格连接，写入 tsv


EXHAUSTED_ERROR = "处理多次中断，已放弃"


def _truncate(message: str) -> str:
    return message if len(message) <= MAX_ERROR_LENGTH else message[: MAX_ERROR_LENGTH - 1] + "…"


class IngestRepository:
    def __init__(self, pool: AsyncConnectionPool) -> None:
        self._pool = pool

    # ------------------------------------------------------------------
    # 读
    # ------------------------------------------------------------------

    async def load_document(self, doc_id: int) -> DocumentInfo | None:
        async with self._pool.connection() as conn, conn.cursor(row_factory=dict_row) as cur:
            await cur.execute(
                "SELECT id, kb_id, file_name, file_type, file_size, file_hash, storage_path, "
                "status, deleted FROM document WHERE id = %s",
                (doc_id,),
            )
            row = await cur.fetchone()
        return DocumentInfo(**row) if row else None

    # ------------------------------------------------------------------
    # 任务认领与文档状态（5.6、5.7）
    # ------------------------------------------------------------------

    async def claim_task(self, task_id: int, max_attempts: int) -> TaskInfo | None:
        """认领任务：条件更新并返回任务信息。

        没有行被更新说明任务已完成或次数用尽，调用方直接 XACK 跳过。

        条件里允许 PROCESSING：Worker 崩溃后消息被重新认领，或同一任务重试时，任务本来就处于该状态。
        attempts < max 让崩溃重启也不会无限重试。认领放在最前面、先于任何有风险的处理，
        所以即使处理过程中进程被杀（如内存不足），次数也已经计入。
        """
        async with self._pool.connection() as conn, conn.cursor(row_factory=dict_row) as cur:
            await cur.execute(
                "UPDATE ingest_task "
                "SET status = 'PROCESSING', attempts = attempts + 1, "
                "    started_at = COALESCE(started_at, now()) "
                "WHERE id = %s AND status IN ('PENDING', 'PROCESSING') AND attempts < %s "
                "RETURNING id, doc_id, kb_id, action, attempts",
                (task_id, max_attempts),
            )
            row = await cur.fetchone()
        return TaskInfo(**row) if row else None

    async def start_document(self, doc_id: int) -> bool:
        """PENDING → PROCESSING。

        允许已是 PROCESSING（重试或重新认领）；READY、FAILED 和已删除的文档不动。
        """
        async with self._pool.connection() as conn:
            cur = await conn.execute(
                "UPDATE document SET status = 'PROCESSING' "
                "WHERE id = %s AND status IN ('PENDING', 'PROCESSING') AND deleted = false",
                (doc_id,),
            )
            return cur.rowcount == 1

    # ------------------------------------------------------------------
    # index / reindex 的结果：一个事务
    # ------------------------------------------------------------------

    async def replace_chunks(
        self, *, task_id: int, doc_id: int, kb_id: int, rows: list[ChunkRow]
    ) -> bool:
        """同一事务内：文档置 READY（守卫）→ 删旧 chunk → 写新 chunk → 任务置 SUCCEEDED。

        - 守卫：文档必须仍是 PROCESSING 且未删除。否则（例如另一个 Worker 已经完成）返回 False，
          什么都不写，旧数据保持原样。UPDATE 会锁住文档行，并发的两个 Worker 里后到的那个在等锁
          之后重新判断条件，看到 READY 就放弃，不会产生重复的 chunk。
        - 任何一步抛异常，整个事务回滚：不会留下写了一半的 chunk，
          也不会留下 READY 但没有 chunk 的文档。
        - 先删后写，所以重复执行（reindex、重新认领）结果相同：入库是幂等的（5.6）。
        """
        async with self._pool.connection() as conn:
            guard = await conn.execute(
                "UPDATE document SET status = 'READY', chunk_count = %s, error_msg = NULL "
                "WHERE id = %s AND status = 'PROCESSING' AND deleted = false",
                (len(rows), doc_id),
            )
            if guard.rowcount != 1:
                return False

            await conn.execute("DELETE FROM chunk WHERE doc_id = %s", (doc_id,))
            async with conn.cursor() as cur:
                await cur.executemany(
                    "INSERT INTO chunk (doc_id, kb_id, chunk_index, content, heading_path, "
                    "page_no, char_count, embedding, tsv) "
                    "VALUES (%s, %s, %s, %s, %s, %s, %s, %s, to_tsvector('simple', %s))",
                    [
                        (
                            doc_id,
                            kb_id,
                            r.chunk.chunk_index,
                            r.chunk.content,
                            r.chunk.heading_path,
                            r.chunk.page_no,
                            r.chunk.char_count,
                            Vector(r.embedding),
                            r.tokens,
                        )
                        for r in rows
                    ],
                )
            await self._finish_task(conn, task_id, "SUCCEEDED", None)
        return True

    # ------------------------------------------------------------------
    # 删除类任务：重复执行没有副作用
    # ------------------------------------------------------------------

    async def delete_doc_chunks(self, *, task_id: int, doc_id: int) -> int:
        async with self._pool.connection() as conn:
            cur = await conn.execute("DELETE FROM chunk WHERE doc_id = %s", (doc_id,))
            deleted = cur.rowcount
            await self._finish_task(conn, task_id, "SUCCEEDED", None)
        return deleted

    async def delete_kb_chunks(self, *, task_id: int, kb_id: int) -> int:
        async with self._pool.connection() as conn:
            cur = await conn.execute("DELETE FROM chunk WHERE kb_id = %s", (kb_id,))
            deleted = cur.rowcount
            await self._finish_task(conn, task_id, "SUCCEEDED", None)
        return deleted

    # ------------------------------------------------------------------
    # 失败
    # ------------------------------------------------------------------

    async def fail(self, *, task_id: int, doc_id: int | None, error_msg: str) -> None:
        """任务置 FAILED；index/reindex 的文档（仍处于 PROCESSING 时）同时置 FAILED。

        失败的 reindex 不会动旧 chunk（替换在一个事务里，没走到那一步）：文档不是 READY，
        检索不会用到它们，下一次成功的入库会把它们换掉。
        """
        message = _truncate(error_msg)
        async with self._pool.connection() as conn:
            await self._finish_task(conn, task_id, "FAILED", message)
            if doc_id is not None:
                await conn.execute(
                    "UPDATE document SET status = 'FAILED', error_msg = %s "
                    "WHERE id = %s AND status = 'PROCESSING'",
                    (message, doc_id),
                )

    async def fail_exhausted(self, task_id: int, max_attempts: int, stale_after_s: float) -> bool:
        """收尾一个次数用尽、却停在 PROCESSING 的任务（5.6"次数耗尽后的收尾"）。

        次数在处理之前就累加，所以处理中途崩溃、或写 FAILED 状态时数据库不可用，都会留下这样的任务：
        再也认领不到，文档也永远停在 PROCESSING。只收尾超过 stale_after_s 没有更新的任务，
        更新过的可能仍在处理（比如补偿投递产生的重复消息）。任务和文档在同一个事务里改。
        返回是否做了收尾。
        """
        async with self._pool.connection() as conn:
            cur = await conn.execute(
                "UPDATE ingest_task SET status = 'FAILED', finished_at = now(), error_msg = %s "
                "WHERE id = %s AND status = 'PROCESSING' AND attempts >= %s "
                "AND updated_at < now() - make_interval(secs => %s) "
                "RETURNING doc_id, action",
                (EXHAUSTED_ERROR, task_id, max_attempts, stale_after_s),
            )
            row = await cur.fetchone()
            if row is None:
                return False
            doc_id, action = row
            if doc_id is not None and action in ("index", "reindex"):
                await conn.execute(
                    "UPDATE document SET status = 'FAILED', error_msg = %s "
                    "WHERE id = %s AND status = 'PROCESSING'",
                    (EXHAUSTED_ERROR, doc_id),
                )
        return True

    @staticmethod
    async def _finish_task(conn, task_id: int, status: str, error_msg: str | None) -> None:
        await conn.execute(
            "UPDATE ingest_task SET status = %s, finished_at = now(), error_msg = %s "
            "WHERE id = %s AND status = 'PROCESSING'",
            (status, error_msg, task_id),
        )
