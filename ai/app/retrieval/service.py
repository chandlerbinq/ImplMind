"""检索服务：把查询文本向量化，再在授权的知识库范围内做向量检索。

返回的是原始 Top-K，不做相关度阈值判断：评测、MCP 等调用方需要看到真实分数，
"要不要调用大模型"的决定属于问答层（见 docs/adr/0004-retrieve-contract.md）。
"""

import logging
import time
from collections.abc import Sequence
from typing import Protocol

from app.retrieval.search import RetrievedChunk, VectorSearch

logger = logging.getLogger(__name__)


class Embedder(Protocol):
    async def embed(self, texts: list[str]) -> list[list[float]]: ...


class RetrievalService:
    def __init__(self, embedder: Embedder, search: VectorSearch, *, default_top_k: int = 5) -> None:
        self._embedder = embedder
        self._search = search
        self._default_top_k = default_top_k

    async def retrieve(
        self, query: str, kb_ids: Sequence[int], top_k: int | None = None
    ) -> list[RetrievedChunk]:
        top_k = top_k if top_k is not None else self._default_top_k
        if not kb_ids:
            # 没有可检索的知识库：不花一次 Embedding 调用，也不会退化成"全部知识库"
            return []

        started = time.perf_counter()
        (vector,) = await self._embedder.embed([query])
        embedded = time.perf_counter()
        chunks = await self._search.search(vector, kb_ids, top_k)
        finished = time.perf_counter()

        # 只记录规模和耗时，不记录查询文本：提问内容可能包含客户现场的敏感信息
        logger.info(
            "检索完成：查询长度=%d，知识库=%d，top_k=%d，命中=%d，向量化 %.0fms，检索 %.0fms",
            len(query),
            len(kb_ids),
            top_k,
            len(chunks),
            (embedded - started) * 1000,
            (finished - embedded) * 1000,
        )
        return chunks
