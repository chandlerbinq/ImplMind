"""Embedding 客户端：OpenAI 兼容接口，批量调用，校验返回的向量。"""

import logging
import time

import openai

from app.core.config import EMBEDDING_DIM, Settings
from app.llm.errors import EmbeddingError

logger = logging.getLogger(__name__)


class EmbeddingClient:
    def __init__(
        self,
        *,
        base_url: str,
        api_key: str,
        model: str,
        dim: int = EMBEDDING_DIM,
        batch_size: int = 32,
        timeout: float = 30,
        max_retries: int = 2,
        http_client=None,
    ) -> None:
        if batch_size < 1:
            raise ValueError("batch_size 必须 >= 1")
        self._model = model
        self._dim = dim
        self._batch_size = batch_size
        # max_retries 由 SDK 处理 429、5xx 和连接错误（带退避）。
        # Worker 层另有"最多 3 次、间隔 5 秒和 30 秒"的任务级重试，两者互补。
        self._client = openai.AsyncOpenAI(
            base_url=base_url,
            api_key=api_key,
            timeout=timeout,
            max_retries=max_retries,
            http_client=http_client,
        )

    @classmethod
    def from_settings(cls, settings: Settings, **overrides) -> "EmbeddingClient":
        if settings.embedding_api_key is None:
            raise EmbeddingError("未配置 EMBEDDING_API_KEY")
        return cls(
            base_url=settings.embedding_base_url,
            api_key=settings.embedding_api_key.get_secret_value(),
            model=settings.embedding_model,
            dim=settings.embedding_dim,
            batch_size=settings.embedding_batch_size,
            **overrides,
        )

    async def aclose(self) -> None:
        """释放底层的 HTTP 连接。长期运行的 API 进程在关闭时调用。"""
        await self._client.close()

    async def embed(self, texts: list[str]) -> list[list[float]]:
        """把文本列表转成向量，返回顺序与输入一致。按 batch_size 分批请求。"""
        if not texts:
            return []
        # 空文本会被多数接口拒绝（400），在这里给出明确的错误，而不是让整批失败后难以定位
        for i, text in enumerate(texts):
            if not text or not text.strip():
                raise ValueError(f"第 {i} 条文本为空，不能向量化")

        vectors: list[list[float]] = []
        for start in range(0, len(texts), self._batch_size):
            batch = texts[start : start + self._batch_size]
            vectors.extend(await self._embed_batch(batch))
        return vectors

    async def embed_one(self, text: str) -> list[float]:
        return (await self.embed([text]))[0]

    async def _embed_batch(self, batch: list[str]) -> list[list[float]]:
        started = time.perf_counter()
        try:
            response = await self._client.embeddings.create(
                model=self._model, input=batch, encoding_format="float"
            )
        except openai.OpenAIError as exc:
            # 不使用 str(exc)：部分厂商的错误体会回显请求内容
            status = getattr(exc, "status_code", None)
            raise EmbeddingError(
                f"向量化请求失败（{type(exc).__name__}"
                f"{f'，HTTP {status}' if status else ''}，本批 {len(batch)} 条）"
            ) from exc

        # 按 index 排序：规范要求返回顺序与输入一致，但不依赖这一点
        items = sorted(response.data, key=lambda item: item.index)
        if len(items) != len(batch) or [item.index for item in items] != list(range(len(batch))):
            raise EmbeddingError(f"返回 {len(items)} 条向量，期望 {len(batch)} 条且 index 连续")
        for item in items:
            if len(item.embedding) != self._dim:
                raise EmbeddingError(
                    f"向量维度为 {len(item.embedding)}，期望 {self._dim}。"
                    "检查 EMBEDDING_MODEL 是否是 1024 维的 bge-m3"
                )
        logger.info(
            "embedding 批次完成：%d 条，%.0fms", len(batch), (time.perf_counter() - started) * 1000
        )
        return [item.embedding for item in items]
