"""向量检索：带权限过滤的 pgvector 查询（ARCHITECTURE.md 第 6 节）。

这里只做"给定查询向量和知识库范围，取回最相近的切片"。查询文本的向量化、阈值判断都在上层。
本模块只读：整个查询在只读事务里执行，写入会被数据库直接拒绝。
"""

import math
import re
from collections.abc import Sequence
from dataclasses import dataclass

from pgvector import Vector
from psycopg_pool import AsyncConnectionPool

from app.core.config import EMBEDDING_DIM

# pgvector 0.8.0 起才有 hnsw.iterative_scan。更低的版本不会报错，只是带过滤的查询会少返回结果
MIN_PGVECTOR_VERSION = (0, 8, 0)

SCORE_DECIMALS = 6

# 与 ARCHITECTURE.md 第 6 节的 SQL 一致。要点：
# - 所有值都走参数，不拼接字符串。
# - ORDER BY 只能写距离一项：再加排序键，规划器就不能用 HNSW 索引的有序扫描了。
# - 三个 JOIN/WHERE 条件分别防止：已删除文档、chunk 与文档所属知识库不一致、已删除的知识库。
SEARCH_SQL = """
SELECT c.id, c.doc_id, d.file_name, c.content, c.heading_path, c.page_no,
       1 - (c.embedding <=> %(q)s::vector) AS score
FROM chunk c
JOIN document d ON d.id = c.doc_id AND d.kb_id = c.kb_id
               AND d.deleted = false AND d.status = 'READY'
JOIN knowledge_base k ON k.id = c.kb_id AND k.deleted = false
WHERE c.kb_id = ANY(%(kb_ids)s::bigint[])
ORDER BY c.embedding <=> %(q)s::vector
LIMIT %(top_k)s
"""

# SET LOCAL 不能带参数；set_config 的第三个参数为 true 时作用范围同 SET LOCAL（只在当前事务内）
_CONFIGURE_SQL = """
SELECT set_config('hnsw.iterative_scan', 'relaxed_order', true),
       set_config('hnsw.ef_search', %s, true),
       set_config('statement_timeout', %s, true)
"""


class PgvectorVersionError(RuntimeError):
    """pgvector 未安装或版本过低。"""


@dataclass(frozen=True)
class RetrievedChunk:
    chunk_id: int
    doc_id: int
    doc_name: str
    content: str
    heading_path: str | None
    page_no: int | None
    score: float  # 余弦相似度 = 1 - 余弦距离，已保留 6 位小数


def parse_version(text: str) -> tuple[int, ...]:
    """'0.8.7' -> (0, 8, 7)。按数字比较：字符串比较会得出 '0.10.0' < '0.8.0'。"""
    match = re.match(r"(\d+)\.(\d+)(?:\.(\d+))?", text.strip())
    if not match:
        raise PgvectorVersionError(f"无法识别的 pgvector 版本号：{text!r}")
    return tuple(int(part or 0) for part in match.groups())


def ensure_supported_version(version: str) -> None:
    if parse_version(version) < MIN_PGVECTOR_VERSION:
        required = ".".join(map(str, MIN_PGVECTOR_VERSION))
        raise PgvectorVersionError(
            f"pgvector 版本为 {version}，需要 >= {required}：更低的版本没有 iterative_scan，"
            "带过滤的向量检索会静默少返回结果"
        )


async def check_pgvector_version(pool: AsyncConnectionPool) -> str:
    async with pool.connection() as conn:
        cur = await conn.execute("SELECT extversion FROM pg_extension WHERE extname = 'vector'")
        row = await cur.fetchone()
    if row is None:
        raise PgvectorVersionError("数据库里没有 vector 扩展（应由 Flyway V1 创建）")
    ensure_supported_version(row[0])
    return row[0]


def rows_to_chunks(rows: Sequence[Sequence]) -> list[RetrievedChunk]:
    """把查询结果行转成 RetrievedChunk，按相似度从高到低排好。

    iterative_scan 的 relaxed_order 允许索引返回轻微乱序的行（以此换取过滤后凑够条数），
    所以必须在这里重新排序；同分时按 chunk_id 排，让顺序确定。
    """
    chunks = [
        RetrievedChunk(
            chunk_id=row[0],
            doc_id=row[1],
            doc_name=row[2],
            content=row[3],
            heading_path=row[4],
            page_no=row[5],
            score=round(float(row[6]), SCORE_DECIMALS),
        )
        for row in rows
    ]
    chunks.sort(key=lambda c: (-c.score, c.chunk_id))
    return chunks


class VectorSearch:
    def __init__(
        self,
        pool: AsyncConnectionPool,
        *,
        ef_search: int = 100,
        statement_timeout_ms: int = 10_000,
    ) -> None:
        self._pool = pool
        self._ef_search = ef_search
        self._statement_timeout_ms = statement_timeout_ms

    async def search(
        self, query_vector: Sequence[float], kb_ids: Sequence[int], top_k: int
    ) -> list[RetrievedChunk]:
        """在 kb_ids 范围内取与 query_vector 最相近的 top_k 个切片，按相似度从高到低返回。"""
        if top_k < 1:
            raise ValueError("top_k 必须 >= 1")
        if len(query_vector) != EMBEDDING_DIM:
            raise ValueError(f"查询向量维度为 {len(query_vector)}，期望 {EMBEDDING_DIM}")
        if not all(math.isfinite(x) for x in query_vector):
            raise ValueError("查询向量包含 NaN 或无穷大")
        if not kb_ids:
            return []  # 没有可检索的范围：不查库，更不会退化成"全部知识库"

        params = {"q": Vector(list(query_vector)), "kb_ids": list(kb_ids), "top_k": top_k}
        async with self._pool.connection() as conn, conn.transaction():
            # 必须是事务里的第一条语句。检索是纯读取，只读事务让任何写入在数据库层就失败
            await conn.execute("SET TRANSACTION READ ONLY")
            await conn.execute(
                _CONFIGURE_SQL, (str(self._ef_search), str(self._statement_timeout_ms))
            )
            cur = await conn.execute(SEARCH_SQL, params)
            rows = await cur.fetchall()

        return rows_to_chunks(rows)
