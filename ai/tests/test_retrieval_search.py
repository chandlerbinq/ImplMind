"""带权限过滤的向量检索：真实 PostgreSQL + pgvector。

这里的数据量很小，规划器会选顺序扫描，测的是过滤和排序的**逻辑**。
HNSW 索引路径、iterative_scan 在 test_retrieval_hnsw.py 里单独验证。
"""

import psycopg
import pytest
from psycopg_pool import AsyncConnectionPool

from app.core.config import Settings
from app.core.db import create_pool
from app.retrieval import search as search_module
from app.retrieval.search import (
    PgvectorVersionError,
    RetrievedChunk,
    VectorSearch,
    check_pgvector_version,
    ensure_supported_version,
    parse_version,
    rows_to_chunks,
)
from tests.db_helpers import add_chunk, fetch_all, fetch_one, seed
from tests.fakes import DIM, mixed_vector

QUERY = mixed_vector({0: 1})


async def ready_doc(pool: AsyncConnectionPool, **kwargs):
    return await seed(pool, doc_status="READY", **kwargs)


# ------------------------------------------------------------------ 基本行为


async def test_returns_fields_and_orders_by_similarity(pool: AsyncConnectionPool) -> None:
    s = await ready_doc(pool, file_name="部署手册.pdf")
    far = await add_chunk(pool, doc_id=s.doc_id, kb_id=s.kb_id, index=0, content="远",
                          vector=mixed_vector({0: 1, 1: 3}))  # fmt: skip
    near = await add_chunk(
        pool,
        doc_id=s.doc_id,
        kb_id=s.kb_id,
        index=1,
        content="近",
        heading_path="部署手册 > 3. 安装",
        page_no=12,
        vector=mixed_vector({0: 3, 1: 4}),  # 与查询的余弦相似度 0.6
    )

    result = await VectorSearch(pool).search(QUERY, [s.kb_id], top_k=5)

    assert [c.chunk_id for c in result] == [near, far]
    best = result[0]
    assert best == RetrievedChunk(
        chunk_id=near,
        doc_id=s.doc_id,
        doc_name="部署手册.pdf",
        content="近",
        heading_path="部署手册 > 3. 安装",
        page_no=12,
        score=0.6,
    )
    assert result[1].heading_path is None
    assert result[1].page_no is None
    assert result[0].score > result[1].score


async def test_top_k_limits_the_number_of_results(pool: AsyncConnectionPool) -> None:
    s = await ready_doc(pool)
    for i in range(6):
        await add_chunk(pool, doc_id=s.doc_id, kb_id=s.kb_id, index=i,
                        vector=mixed_vector({0: 1, 1 + i: 1}))  # fmt: skip
    assert len(await VectorSearch(pool).search(QUERY, [s.kb_id], top_k=4)) == 4
    assert len(await VectorSearch(pool).search(QUERY, [s.kb_id], top_k=50)) == 6


async def test_ties_are_ordered_by_chunk_id(pool: AsyncConnectionPool) -> None:
    s = await ready_doc(pool)
    ids = [
        await add_chunk(pool, doc_id=s.doc_id, kb_id=s.kb_id, index=i, vector=QUERY)
        for i in range(5)
    ]
    result = await VectorSearch(pool).search(QUERY, [s.kb_id], top_k=5)
    assert [c.chunk_id for c in result] == sorted(ids)
    assert {c.score for c in result} == {1.0}


async def test_score_is_rounded_to_six_decimals(pool: AsyncConnectionPool) -> None:
    s = await ready_doc(pool)
    await add_chunk(pool, doc_id=s.doc_id, kb_id=s.kb_id, vector=mixed_vector({0: 1, 1: 2}))
    (chunk,) = await VectorSearch(pool).search(QUERY, [s.kb_id], top_k=1)
    assert chunk.score == pytest.approx(1 / 5**0.5, abs=1e-6)
    assert chunk.score == round(chunk.score, 6)


# ------------------------------------------------------------------ 权限过滤


async def test_chunks_of_other_knowledge_bases_are_never_returned(
    pool: AsyncConnectionPool,
) -> None:
    mine = await ready_doc(pool, kb_name="我的库")
    other = await ready_doc(pool, kb_name="别人的库", username="other")
    # 诱饵：别的知识库里与查询完全相同的向量（相似度 1.0），本应排第一
    bait = await add_chunk(
        pool, doc_id=other.doc_id, kb_id=other.kb_id, content="机密", vector=QUERY
    )
    mine_chunk = await add_chunk(
        pool, doc_id=mine.doc_id, kb_id=mine.kb_id, vector=mixed_vector({0: 1, 1: 5})
    )

    result = await VectorSearch(pool).search(QUERY, [mine.kb_id], top_k=5)

    assert [c.chunk_id for c in result] == [mine_chunk]
    assert bait not in [c.chunk_id for c in result]


async def test_multiple_knowledge_bases_are_unioned(pool: AsyncConnectionPool) -> None:
    a = await ready_doc(pool, kb_name="A")
    b = await ready_doc(pool, kb_name="B", username="u2")
    c = await ready_doc(pool, kb_name="C", username="u3")
    ca = await add_chunk(pool, doc_id=a.doc_id, kb_id=a.kb_id, vector=mixed_vector({0: 1, 1: 1}))
    cb = await add_chunk(pool, doc_id=b.doc_id, kb_id=b.kb_id, vector=mixed_vector({0: 1, 2: 1}))
    await add_chunk(pool, doc_id=c.doc_id, kb_id=c.kb_id, vector=QUERY)

    result = await VectorSearch(pool).search(QUERY, [a.kb_id, b.kb_id], top_k=5)

    assert {x.chunk_id for x in result} == {ca, cb}


async def test_duplicate_kb_ids_do_not_duplicate_results(pool: AsyncConnectionPool) -> None:
    s = await ready_doc(pool)
    await add_chunk(pool, doc_id=s.doc_id, kb_id=s.kb_id, vector=QUERY)
    result = await VectorSearch(pool).search(QUERY, [s.kb_id, s.kb_id], top_k=5)
    assert len(result) == 1


@pytest.mark.parametrize("status", ["PENDING", "PROCESSING", "FAILED"])
async def test_documents_that_are_not_ready_are_excluded(
    pool: AsyncConnectionPool, status: str
) -> None:
    s = await seed(pool, doc_status=status)
    await add_chunk(pool, doc_id=s.doc_id, kb_id=s.kb_id, vector=QUERY)
    assert await VectorSearch(pool).search(QUERY, [s.kb_id], top_k=5) == []


async def test_soft_deleted_documents_are_excluded(pool: AsyncConnectionPool) -> None:
    s = await ready_doc(pool, deleted=True)
    await add_chunk(pool, doc_id=s.doc_id, kb_id=s.kb_id, vector=QUERY)
    assert await VectorSearch(pool).search(QUERY, [s.kb_id], top_k=5) == []


async def test_soft_deleted_knowledge_base_is_excluded(pool: AsyncConnectionPool) -> None:
    s = await ready_doc(pool)
    await add_chunk(pool, doc_id=s.doc_id, kb_id=s.kb_id, vector=QUERY)
    async with pool.connection() as conn:
        await conn.execute("UPDATE knowledge_base SET deleted = true WHERE id = %s", (s.kb_id,))
    assert await VectorSearch(pool).search(QUERY, [s.kb_id], top_k=5) == []


async def test_chunk_whose_kb_differs_from_its_document_is_excluded(
    pool: AsyncConnectionPool,
) -> None:
    """数据不一致的防御：chunk.kb_id 指向 B，但文档属于 A。查询 B 时不能带出 A 的文档内容。"""
    a = await ready_doc(pool, kb_name="A")
    b = await ready_doc(pool, kb_name="B", username="u2")
    await add_chunk(pool, doc_id=a.doc_id, kb_id=b.kb_id, content="错位", vector=QUERY)

    assert await VectorSearch(pool).search(QUERY, [b.kb_id], top_k=5) == []
    assert await VectorSearch(pool).search(QUERY, [a.kb_id], top_k=5) == []


async def test_unknown_knowledge_base_returns_nothing(pool: AsyncConnectionPool) -> None:
    s = await ready_doc(pool)
    await add_chunk(pool, doc_id=s.doc_id, kb_id=s.kb_id, vector=QUERY)
    assert await VectorSearch(pool).search(QUERY, [s.kb_id + 999], top_k=5) == []


async def test_empty_kb_ids_returns_nothing_without_touching_the_database() -> None:
    class ExplodingPool:
        def connection(self):
            raise AssertionError("空的知识库范围不应查询数据库")

    assert await VectorSearch(ExplodingPool()).search(QUERY, [], top_k=5) == []  # type: ignore[arg-type]


# ------------------------------------------------------------------ 参数校验


@pytest.mark.parametrize("length", [0, 3, DIM - 1, DIM + 1])
async def test_wrong_vector_dimension_is_rejected(pool: AsyncConnectionPool, length: int) -> None:
    with pytest.raises(ValueError, match="维度"):
        await VectorSearch(pool).search([0.1] * length, [1], top_k=5)


@pytest.mark.parametrize("bad", [float("nan"), float("inf"), float("-inf")])
async def test_non_finite_vector_is_rejected(pool: AsyncConnectionPool, bad: float) -> None:
    vector = list(QUERY)
    vector[7] = bad
    with pytest.raises(ValueError, match="NaN"):
        await VectorSearch(pool).search(vector, [1], top_k=5)


@pytest.mark.parametrize("top_k", [0, -1])
async def test_non_positive_top_k_is_rejected(pool: AsyncConnectionPool, top_k: int) -> None:
    with pytest.raises(ValueError, match="top_k"):
        await VectorSearch(pool).search(QUERY, [1], top_k=top_k)


# ------------------------------------------------------------------ 事务与会话设置

# 与 SEARCH_SQL 同样的 7 列、同样的 3 个参数，但返回的是"此刻生效的设置"。
# set_config 对拼错的设置名也不会报错（只是新建一个无效果的占位项），
# 所以必须在查询所在的事务里读回来，才能证明名字写对了、确实生效
PROBE_SQL = """
SELECT 0::bigint, 0::bigint,
       current_setting('transaction_read_only'),
       current_setting('hnsw.iterative_scan') || '|' || current_setting('hnsw.ef_search')
         || '|' || current_setting('statement_timeout'),
       NULL::text, NULL::int,
       0::float8 * (cardinality(%(kb_ids)s::bigint[]) + %(top_k)s::int + vector_dims(%(q)s::vector))
"""


async def test_query_runs_in_a_read_only_transaction_with_the_configured_settings(
    pool: AsyncConnectionPool, monkeypatch: pytest.MonkeyPatch
) -> None:
    monkeypatch.setattr(search_module, "SEARCH_SQL", PROBE_SQL)
    (probe,) = await VectorSearch(pool, ef_search=321, statement_timeout_ms=4567).search(
        QUERY, [1], top_k=5
    )
    assert probe.doc_name == "on"  # transaction_read_only
    assert probe.content == "relaxed_order|321|4567ms"


async def test_settings_do_not_leak_into_the_pooled_connection(pg_settings: Settings) -> None:
    one = await create_pool(pg_settings, min_size=1, max_size=1)  # 只有一个连接，必然复用
    show = (
        "SELECT current_setting('hnsw.iterative_scan'), current_setting('hnsw.ef_search'), "
        "current_setting('statement_timeout'), current_setting('transaction_read_only')"
    )
    try:
        s = await ready_doc(one)
        await add_chunk(one, doc_id=s.doc_id, kb_id=s.kb_id, vector=QUERY)
        # 以搜索之前的值为基准，而不是写死默认值：pgvector 的默认值随版本会变
        before = await fetch_one(one, show)
        await VectorSearch(one, ef_search=777, statement_timeout_ms=1234).search(
            QUERY, [s.kb_id], top_k=1
        )
        after = await fetch_one(one, show)
        assert after == before
        assert after[1:] != ("777", "1234ms", "on")  # 基准值本身不是我们设置过的值，对比才有意义
        assert after[0] != "relaxed_order"
    finally:
        await one.close()


async def test_statement_timeout_cancels_slow_queries_and_frees_the_connection(
    pg_settings: Settings, monkeypatch: pytest.MonkeyPatch
) -> None:
    slow = """
    SELECT 0::bigint, 0::bigint, 'x', 'y', NULL::text, NULL::int, 0::float8
    FROM pg_sleep(5)
    WHERE cardinality(%(kb_ids)s::bigint[]) + %(top_k)s::int + vector_dims(%(q)s::vector) > 0
    """
    monkeypatch.setattr(search_module, "SEARCH_SQL", slow)
    one = await create_pool(pg_settings, min_size=1, max_size=1)
    try:
        with pytest.raises(psycopg.errors.QueryCanceled):
            await VectorSearch(one, statement_timeout_ms=200).search(QUERY, [1], top_k=1)
        # 连接已回滚并归还，可以继续使用
        assert await fetch_all(one, "SELECT 1") == [(1,)]
    finally:
        await one.close()


async def test_a_write_inside_the_search_transaction_is_rejected(
    pool: AsyncConnectionPool, monkeypatch: pytest.MonkeyPatch
) -> None:
    s = await ready_doc(pool)
    await add_chunk(pool, doc_id=s.doc_id, kb_id=s.kb_id, content="原文", vector=QUERY)
    writer = """
    WITH w AS (
      UPDATE chunk SET content = '被改写'
      WHERE cardinality(%(kb_ids)s::bigint[]) + %(top_k)s::int + vector_dims(%(q)s::vector) > 0
      RETURNING id, doc_id, content
    )
    SELECT id, doc_id, 'x', content, NULL::text, NULL::int, 0::float8 FROM w
    """
    monkeypatch.setattr(search_module, "SEARCH_SQL", writer)
    with pytest.raises(psycopg.errors.ReadOnlySqlTransaction):
        await VectorSearch(pool).search(QUERY, [s.kb_id], top_k=1)
    assert (await fetch_one(pool, "SELECT content FROM chunk"))[0] == "原文"


# ------------------------------------------------------------------ 版本检查


@pytest.mark.parametrize("version", ["0.8.0", "0.8.7", "0.10.0", "0.9.1", "1.0.0", "0.8"])
def test_supported_pgvector_versions_pass(version: str) -> None:
    ensure_supported_version(version)


@pytest.mark.parametrize("version", ["0.7.4", "0.7.99", "0.5.1", "0.1.0"])
def test_old_pgvector_versions_are_rejected(version: str) -> None:
    with pytest.raises(PgvectorVersionError, match="iterative_scan"):
        ensure_supported_version(version)


def test_versions_are_compared_numerically_not_as_strings() -> None:
    assert parse_version("0.10.0") > parse_version("0.8.0")  # 字符串比较会得到相反的结果
    assert parse_version("0.8.7") == (0, 8, 7)
    assert parse_version("0.8") == (0, 8, 0)


@pytest.mark.parametrize("garbage", ["", "abc", "v0.8.0", "."])
def test_unparseable_versions_are_rejected(garbage: str) -> None:
    with pytest.raises(PgvectorVersionError):
        parse_version(garbage)


async def test_check_reads_the_installed_extension_version(pool: AsyncConnectionPool) -> None:
    version = await check_pgvector_version(pool)
    assert parse_version(version) >= (0, 8, 0)
    assert (
        version
        == (await fetch_one(pool, "SELECT extversion FROM pg_extension WHERE extname='vector'"))[0]
    )


async def test_check_fails_when_the_extension_is_missing(
    pool: AsyncConnectionPool, monkeypatch: pytest.MonkeyPatch
) -> None:
    class Cur:
        async def fetchone(self):
            return None

    class Conn:
        async def execute(self, *_):
            return Cur()

    class Ctx:
        async def __aenter__(self):
            return Conn()

        async def __aexit__(self, *_):
            return False

    class FakePool:
        def connection(self):
            return Ctx()

    with pytest.raises(PgvectorVersionError, match="vector 扩展"):
        await check_pgvector_version(FakePool())  # type: ignore[arg-type]


# ------------------------------------------------------------------ 结果整理


def _row(chunk_id: int, score: float) -> tuple:
    return (chunk_id, 1, "文档", f"内容{chunk_id}", None, None, score)


def test_rows_are_sorted_by_score_descending() -> None:
    """relaxed_order 可能让索引返回乱序的行：乱序输入必须被排好。"""
    rows = [_row(1, 0.5), _row(2, 0.9), _row(3, 0.7)]
    assert [c.chunk_id for c in rows_to_chunks(rows)] == [2, 3, 1]


def test_equal_scores_are_ordered_by_chunk_id() -> None:
    rows = [_row(9, 0.8), _row(3, 0.8), _row(5, 0.8), _row(1, 0.9)]
    assert [c.chunk_id for c in rows_to_chunks(rows)] == [1, 3, 5, 9]


def test_scores_that_differ_only_beyond_six_decimals_count_as_equal() -> None:
    # 排序用的是对外返回的（四舍五入后的）分数，所以顺序与调用方看到的分数一致
    rows = [_row(7, 0.8000004), _row(2, 0.8000001)]
    chunks = rows_to_chunks(rows)
    assert [c.score for c in chunks] == [0.8, 0.8]
    assert [c.chunk_id for c in chunks] == [2, 7]


def test_no_rows_gives_an_empty_list() -> None:
    assert rows_to_chunks([]) == []
