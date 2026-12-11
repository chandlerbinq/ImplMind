import logging

import pytest
from psycopg_pool import AsyncConnectionPool

from app.llm.errors import EmbeddingError
from app.retrieval.search import VectorSearch
from app.retrieval.service import RetrievalService
from tests.db_helpers import add_chunk, seed
from tests.fakes import FakeEmbedder, vector_for

SECRET_QUERY = "客户现场-绝密-ZX9Q-查询内容"


def service(pool: AsyncConnectionPool, embedder: FakeEmbedder, **kwargs) -> RetrievalService:
    return RetrievalService(embedder, VectorSearch(pool), **kwargs)


async def test_embeds_the_query_once_and_searches_with_that_vector(
    pool: AsyncConnectionPool,
) -> None:
    s = await seed(pool, doc_status="READY", file_name="手册.md")
    exact = await add_chunk(pool, doc_id=s.doc_id, kb_id=s.kb_id, vector=vector_for("怎么安装"))
    await add_chunk(pool, doc_id=s.doc_id, kb_id=s.kb_id, index=1, vector=vector_for("别的内容"))
    embedder = FakeEmbedder()

    result = await service(pool, embedder).retrieve("怎么安装", [s.kb_id], top_k=1)

    assert embedder.calls == [["怎么安装"]]  # 恰好一次，传入的是原样的查询
    assert [c.chunk_id for c in result] == [exact]
    assert result[0].score == 1.0


async def test_top_k_defaults_to_the_configured_value(pool: AsyncConnectionPool) -> None:
    s = await seed(pool, doc_status="READY")
    for i in range(6):
        await add_chunk(pool, doc_id=s.doc_id, kb_id=s.kb_id, index=i, vector=vector_for(f"c{i}"))
    svc = service(pool, FakeEmbedder(), default_top_k=3)

    assert len(await svc.retrieve("q", [s.kb_id])) == 3
    assert len(await svc.retrieve("q", [s.kb_id], top_k=5)) == 5


async def test_empty_scope_calls_neither_the_embedding_service_nor_the_database() -> None:
    class ExplodingPool:
        def connection(self):
            raise AssertionError("不应访问数据库")

    embedder = FakeEmbedder()
    svc = RetrievalService(embedder, VectorSearch(ExplodingPool()))  # type: ignore[arg-type]

    assert await svc.retrieve("任何问题", []) == []
    assert embedder.calls == []


async def test_embedding_failure_is_propagated_not_swallowed(pool: AsyncConnectionPool) -> None:
    s = await seed(pool, doc_status="READY")
    embedder = FakeEmbedder(fail_times=1, error=EmbeddingError("向量化请求失败（APITimeoutError）"))
    with pytest.raises(EmbeddingError):
        await service(pool, embedder).retrieve("q", [s.kb_id])


async def test_query_text_is_never_logged(
    pool: AsyncConnectionPool, caplog: pytest.LogCaptureFixture
) -> None:
    s = await seed(pool, doc_status="READY")
    await add_chunk(pool, doc_id=s.doc_id, kb_id=s.kb_id, vector=vector_for(SECRET_QUERY))
    caplog.set_level(logging.DEBUG)

    await service(pool, FakeEmbedder()).retrieve(SECRET_QUERY, [s.kb_id])
    # 失败路径同样不能把查询写进日志
    failing = FakeEmbedder(fail_times=1)
    with pytest.raises(EmbeddingError):
        await service(pool, failing).retrieve(SECRET_QUERY, [s.kb_id])

    assert SECRET_QUERY not in caplog.text
    assert any("检索完成" in r.getMessage() for r in caplog.records)  # 日志确实记录了，只是没有原文


async def test_log_line_reports_sizes_and_timings(
    pool: AsyncConnectionPool, caplog: pytest.LogCaptureFixture
) -> None:
    s = await seed(pool, doc_status="READY")
    await add_chunk(pool, doc_id=s.doc_id, kb_id=s.kb_id, vector=vector_for("abcd"))
    caplog.set_level(logging.INFO, logger="app.retrieval.service")

    await service(pool, FakeEmbedder()).retrieve("abcd", [s.kb_id], top_k=3)

    (line,) = [r.getMessage() for r in caplog.records if "检索完成" in r.getMessage()]
    for fragment in ("查询长度=4", "知识库=1", "top_k=3", "命中=1", "向量化", "检索"):
        assert fragment in line, line
