"""API 进程持有的长生命周期资源：数据库连接池、模型客户端，以及建立在它们之上的服务。

测试可以直接构造 Resources 注入（见 create_app 的 resources 参数），不必连接真实的外部服务。
"""

from collections.abc import AsyncIterator
from contextlib import asynccontextmanager
from dataclasses import dataclass

from app.core.config import Settings
from app.core.db import create_pool
from app.llm.embedding import EmbeddingClient
from app.retrieval.search import VectorSearch, check_pgvector_version
from app.retrieval.service import RetrievalService

# 查询向量化在用户等待的路径上：比入库用的 30 秒短得多，且只重试一次
QUERY_EMBEDDING_TIMEOUT_SECONDS = 10
QUERY_EMBEDDING_MAX_RETRIES = 1
# API 进程的连接数上限。4 vCPU / 8GB 的单机上，Java、Worker、API 加起来远低于 PostgreSQL 的默认上限
API_POOL_MAX_SIZE = 5


@dataclass
class Resources:
    retrieval: RetrievalService


def missing_settings(settings: Settings) -> list[str]:
    """API 进程运行必需、但没有默认值的配置。只返回变量名，不涉及值。"""
    required = {
        "POSTGRES_PASSWORD": settings.postgres_password,
        "EMBEDDING_API_KEY": settings.embedding_api_key,
    }
    # 空串也算缺失：`POSTGRES_PASSWORD=` 得到的是空串而不是 None
    return [
        name
        for name, value in required.items()
        if value is None or not value.get_secret_value().strip()
    ]


@asynccontextmanager
async def open_resources(settings: Settings) -> AsyncIterator[Resources]:
    """建立连接并做启动自检。任何一项失败都让进程启动失败：宁可立刻退出并说明原因，
    也不要带着一个每次请求都返回 503 的服务"在运行"。"""
    missing = missing_settings(settings)
    if missing:
        raise RuntimeError(f"缺少必填配置：{', '.join(missing)}（见 .env.example）")

    pool = await create_pool(settings, min_size=1, max_size=API_POOL_MAX_SIZE)
    embedder = EmbeddingClient.from_settings(
        settings,
        timeout=QUERY_EMBEDDING_TIMEOUT_SECONDS,
        max_retries=QUERY_EMBEDDING_MAX_RETRIES,
    )
    try:
        await check_pgvector_version(pool)
        search = VectorSearch(pool, ef_search=settings.hnsw_ef_search)
        yield Resources(
            retrieval=RetrievalService(embedder, search, default_top_k=settings.retrieve_top_k)
        )
    finally:
        await embedder.aclose()
        await pool.close()
