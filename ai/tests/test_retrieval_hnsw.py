"""HNSW 索引路径上的检索行为：真实 PostgreSQL + pgvector，数据量足以让索引真正参与。

test_retrieval_search.py 的数据很小，规划器会选顺序扫描，那里测不到索引。这里单独建一个库：
- 约 3000 个切片，聚成 30 簇，贴近真实文档的分布；另有一个只有 20 个切片的"稀疏"知识库。
- 删掉 idx_chunk_kb、idx_chunk_doc、唯一约束，并关闭顺序扫描和位图扫描，让规划器只剩 HNSW 一条路，
  再用 EXPLAIN 断言确实走了 idx_chunk_embedding。否则测试可能悄悄走了精确扫描，什么也没验证。
- 库是模块级建一次，所有测试只读，不受其它测试的 TRUNCATE 影响。
"""

import random
import time
from collections.abc import AsyncIterator, Iterator
from dataclasses import dataclass

import psycopg
import pytest
import pytest_asyncio
from pgvector import Vector
from psycopg_pool import AsyncConnectionPool
from testcontainers.community.postgres import PostgresContainer

from app.core.config import Settings
from app.core.db import create_pool
from app.retrieval.search import SEARCH_SQL, VectorSearch
from tests.conftest import PG_PASSWORD, PG_USER, TEST_TOKEN, _migrations
from tests.fakes import DIM

HNSW_DB = "implmind_hnsw"
CLUSTERS = 30
BIG_CHUNKS = 2980
SPARSE_CHUNKS = 20
TOP_K = 5


def _unit(values: list[float]) -> list[float]:
    norm = sum(x * x for x in values) ** 0.5
    return [x / norm for x in values]


def _gauss_vector(rng: random.Random, sigma: float) -> list[float]:
    return [rng.gauss(0, sigma) for _ in range(DIM)]


def _add(a: list[float], b: list[float]) -> list[float]:
    return [x + y for x, y in zip(a, b, strict=True)]


@dataclass
class Corpus:
    settings: Settings
    big_kb: int
    sparse_kb: int
    centers: list[list[float]]
    build_seconds: float


def _vector_text(values: list[float]) -> str:
    return "[" + ",".join(f"{x:.6g}" for x in values) + "]"


@pytest.fixture(scope="module")
def corpus(pg_container: PostgresContainer) -> Iterator[Corpus]:
    rng = random.Random(20260801)
    admin = psycopg.connect(pg_container.conninfo, autocommit=True)
    admin.execute(f"CREATE DATABASE {HNSW_DB}")
    host = pg_container.get_container_host_ip()
    port = int(pg_container.get_exposed_port(5432))
    conninfo = psycopg.conninfo.make_conninfo(
        host=host, port=port, dbname=HNSW_DB, user=PG_USER, password=PG_PASSWORD
    )

    started = time.perf_counter()
    with psycopg.connect(conninfo, autocommit=True) as conn:
        for migration in _migrations():
            conn.execute(migration.read_text(encoding="utf-8"))
        # 先删索引再批量写入，最后一次性建索引：逐行插入 HNSW 索引慢得多，一次性构建还更快更均匀
        conn.execute("DROP INDEX idx_chunk_embedding")

        user_id = conn.execute(
            "INSERT INTO sys_user (username, password_hash, display_name) "
            "VALUES ('u', 'x', 'u') RETURNING id"
        ).fetchone()[0]
        kbs = [
            conn.execute(
                "INSERT INTO knowledge_base (name, created_by) VALUES (%s, %s) RETURNING id",
                (name, user_id),
            ).fetchone()[0]
            for name in ("大库", "稀疏库")
        ]
        big_kb, sparse_kb = kbs

        def new_doc(kb_id: int, n: int) -> int:
            return conn.execute(
                "INSERT INTO document (kb_id, file_name, file_type, file_size, file_hash, "
                "storage_path, status, uploaded_by) "
                "VALUES (%s, %s, 'md', 1, %s, 'x', 'READY', %s) RETURNING id",
                (kb_id, f"文档{kb_id}-{n}.md", f"{kb_id:032x}{n:032x}", user_id),
            ).fetchone()[0]

        big_docs = [new_doc(big_kb, n) for n in range(30)]
        sparse_docs = [new_doc(sparse_kb, n) for n in range(2)]

        centers = [_unit(_gauss_vector(rng, 1.0)) for _ in range(CLUSTERS)]
        noise_sigma = 0.8 / DIM**0.5  # 噪声长度约为中心向量的 0.8 倍：同簇内余弦约 0.6，簇间约 0

        with conn.cursor().copy(
            "COPY chunk (doc_id, kb_id, chunk_index, content, heading_path, page_no, "
            "char_count, embedding) FROM STDIN"
        ) as copy:
            for i in range(BIG_CHUNKS):
                vec = _unit(_add(centers[i % CLUSTERS], _gauss_vector(rng, noise_sigma)))
                doc_id = big_docs[i % len(big_docs)]
                copy.write_row((doc_id, big_kb, i, f"大库切片 {i}", f"章节 {i % 7}", i % 50 + 1,
                                10, _vector_text(vec)))  # fmt: skip
            for i in range(SPARSE_CHUNKS):
                vec = _unit(_gauss_vector(rng, 1.0))  # 随机方向：与任何簇都不相近
                copy.write_row((sparse_docs[i % 2], sparse_kb, i, f"稀疏库切片 {i}", None, None,
                                10, _vector_text(vec)))  # fmt: skip

        conn.execute("DROP INDEX idx_chunk_kb")
        conn.execute("DROP INDEX idx_chunk_doc")
        conn.execute("ALTER TABLE chunk DROP CONSTRAINT uk_chunk_doc_index")
        conn.execute(
            "CREATE INDEX idx_chunk_embedding ON chunk USING hnsw (embedding vector_cosine_ops)"
        )
        conn.execute("ANALYZE")
    build_seconds = time.perf_counter() - started

    # 只对这个库生效，新建的连接才会带上
    admin.execute(f"ALTER DATABASE {HNSW_DB} SET enable_seqscan = off")
    admin.execute(f"ALTER DATABASE {HNSW_DB} SET enable_bitmapscan = off")

    settings = Settings(
        internal_token=TEST_TOKEN,
        postgres_host=host,
        postgres_port=port,
        postgres_db=HNSW_DB,
        postgres_user=PG_USER,
        postgres_password=PG_PASSWORD,
        ai_db_user=PG_USER,
        ai_db_password=PG_PASSWORD,
        _env_file=None,
    )  # type: ignore[call-arg]
    try:
        yield Corpus(settings, big_kb, sparse_kb, centers, build_seconds)
    finally:
        admin.execute(f"DROP DATABASE IF EXISTS {HNSW_DB} WITH (FORCE)")
        admin.close()


@pytest_asyncio.fixture
async def hnsw_pool(corpus: Corpus) -> AsyncIterator[AsyncConnectionPool]:
    pool = await create_pool(corpus.settings, min_size=1, max_size=2)
    try:
        yield pool
    finally:
        await pool.close()


def query_near(corpus: Corpus, cluster: int, seed: int = 0) -> list[float]:
    rng = random.Random(seed)
    return _unit(_add(corpus.centers[cluster], _gauss_vector(rng, 0.3 / DIM**0.5)))


# ------------------------------------------------------------------ 测试


def test_corpus_was_built_in_reasonable_time(corpus: Corpus) -> None:
    # 不是断言性能，而是让建库耗时在 CI 里可见：如果它变得很慢，应该知道原因
    print(f"HNSW 测试库建库耗时 {corpus.build_seconds:.1f}s")
    assert corpus.build_seconds < 120


async def test_the_query_uses_the_hnsw_index(
    corpus: Corpus, hnsw_pool: AsyncConnectionPool
) -> None:
    """后面所有测试的前提：规划器确实走 idx_chunk_embedding，而不是精确扫描。"""
    params = {"q": Vector(query_near(corpus, 0)), "kb_ids": [corpus.big_kb], "top_k": TOP_K}
    async with hnsw_pool.connection() as conn:
        rows = await (await conn.execute("EXPLAIN " + SEARCH_SQL, params)).fetchall()
    plan = "\n".join(r[0] for r in rows)
    assert "idx_chunk_embedding" in plan, plan


async def test_sparse_knowledge_base_still_returns_top_k(
    corpus: Corpus, hnsw_pool: AsyncConnectionPool
) -> None:
    """知识库很小、查询又与别的库更近时，必须靠 iterative_scan 才能凑够 top_k。"""
    query = query_near(corpus, 3)
    result = await VectorSearch(hnsw_pool).search(query, [corpus.sparse_kb], TOP_K)
    assert len(result) == TOP_K
    assert all(c.content.startswith("稀疏库切片") for c in result)


async def test_without_iterative_scan_the_same_query_comes_up_short(
    corpus: Corpus, hnsw_pool: AsyncConnectionPool
) -> None:
    """对照：不开 iterative_scan，同样的数据和查询返回不足 top_k。证明上一个测试确实依赖它。"""
    params = {"q": Vector(query_near(corpus, 3)), "kb_ids": [corpus.sparse_kb], "top_k": TOP_K}
    async with hnsw_pool.connection() as conn, conn.transaction():
        # 显式关闭：pgvector 的默认值随版本变化（较新的镜像默认是 strict_order），不能依赖默认值
        await conn.execute("SELECT set_config('hnsw.iterative_scan', 'off', true)")
        await conn.execute("SELECT set_config('hnsw.ef_search', '100', true)")
        rows = await (await conn.execute(SEARCH_SQL, params)).fetchall()
    assert len(rows) < TOP_K


async def test_filter_is_applied_on_the_index_path(
    corpus: Corpus, hnsw_pool: AsyncConnectionPool
) -> None:
    """走索引时也不能漏掉权限过滤：只查稀疏库，结果里不能出现大库的切片。"""
    for cluster in range(0, CLUSTERS, 5):
        result = await VectorSearch(hnsw_pool).search(
            query_near(corpus, cluster, seed=cluster), [corpus.sparse_kb], TOP_K
        )
        assert result
        assert {c.content.startswith("大库") for c in result} == {False}


async def test_results_are_sorted_even_though_the_scan_is_relaxed(
    corpus: Corpus, hnsw_pool: AsyncConnectionPool
) -> None:
    for cluster in range(0, CLUSTERS, 3):
        result = await VectorSearch(hnsw_pool).search(
            query_near(corpus, cluster, seed=cluster), [corpus.big_kb, corpus.sparse_kb], 20
        )
        scores = [c.score for c in result]
        assert scores == sorted(scores, reverse=True)
        assert len(result) == 20


async def test_recall_against_exact_search(corpus: Corpus, hnsw_pool: AsyncConnectionPool) -> None:
    """近似检索与精确检索的重合度。HNSW 构建带随机性，所以只要求明显高于随机，不要求 100%。"""
    top_k = 10
    searcher = VectorSearch(hnsw_pool)
    hits = total = 0
    for cluster in range(CLUSTERS):
        query = query_near(corpus, cluster, seed=1000 + cluster)
        approx = {c.chunk_id for c in await searcher.search(query, [corpus.big_kb], top_k)}

        async with hnsw_pool.connection() as conn, conn.transaction():
            # 关掉索引扫描、打开顺序扫描：同样的 SQL 变成精确的全表计算，作为标准答案
            await conn.execute("SELECT set_config('enable_indexscan', 'off', true)")
            await conn.execute("SELECT set_config('enable_seqscan', 'on', true)")
            rows = await (
                await conn.execute(
                    SEARCH_SQL, {"q": Vector(query), "kb_ids": [corpus.big_kb], "top_k": top_k}
                )
            ).fetchall()
        exact = {r[0] for r in rows}
        assert len(exact) == top_k
        hits += len(approx & exact)
        total += top_k

    recall = hits / total
    print(f"recall@{top_k} = {recall:.3f}")
    assert recall >= 0.8, recall
