"""处理流水线：文件字节 → 解析 → 切分 → 分词 → 向量化 → 可入库的行。

不碰数据库和 Redis，输入输出都是内存里的数据，所以能脱离基础设施充分测试。
"""

import asyncio
import logging
import time
from typing import Protocol

from app.ingest.chunker import Chunk, chunk_blocks
from app.ingest.errors import PermanentIngestError, RetryableIngestError
from app.ingest.models import ParsedDocument, ParseError
from app.ingest.parser import parse_document
from app.ingest.repository import ChunkRow
from app.ingest.tokenizer import to_tsv_tokens
from app.llm.errors import EmbeddingError

logger = logging.getLogger(__name__)


class Embedder(Protocol):
    async def embed(self, texts: list[str]) -> list[list[float]]: ...


def _parse_and_chunk(
    data: bytes,
    file_type: str,
    file_name: str,
    chunk_size: int,
    chunk_overlap: int,
    clean_noise: bool,
) -> tuple[ParsedDocument, list[Chunk], list[str]]:
    """同步的 CPU 密集部分，整体在一个工作线程里执行。

    分词放在这里而不是向量化之后：它只依赖文本、不涉及网络，且分词异常应当尽早暴露。
    """
    parsed = parse_document(data, file_type, file_name, clean_noise=clean_noise)
    chunks = chunk_blocks(parsed.blocks, chunk_size=chunk_size, chunk_overlap=chunk_overlap)
    return parsed, chunks, [to_tsv_tokens(c.content) for c in chunks]


async def build_chunk_rows(
    data: bytes,
    *,
    file_type: str,
    file_name: str,
    embedder: Embedder,
    chunk_size: int,
    chunk_overlap: int,
    clean_noise: bool = True,
) -> list[ChunkRow]:
    started = time.perf_counter()

    # 解析、切分、分词都是 CPU 密集的（PyMuPDF、python-docx、jieba），整体放到线程里执行，
    # 避免堵住事件循环：事件循环被占住时，Redis 连接的保活和超时处理都会停摆。
    # 实测 100 页 PDF 的解析约 0.1 秒、切分约 0.02 秒、分词约 0.4 秒，单看都不大，
    # 但文档越大越久，没有理由让它们占着事件循环。
    try:
        parsed, chunks, tokens = await asyncio.to_thread(
            _parse_and_chunk, data, file_type, file_name, chunk_size, chunk_overlap, clean_noise
        )
    except ParseError as exc:
        # 解析错误的消息是为展示给用户而写的（见 ParseError 的文档），文件本身有问题，重试没有意义
        raise PermanentIngestError(str(exc)) from exc

    logger.info(
        "解析与切分完成：%d 个文本块 → %d 个 chunk，结构识别=%s，%.0fms",
        len(parsed.blocks),
        len(chunks),
        parsed.has_structure,
        (time.perf_counter() - started) * 1000,
    )
    if not chunks:
        # 合法：空文档、只有空白的文档。文档会置为 READY，chunk_count = 0
        return []

    try:
        vectors = await embedder.embed([c.content for c in chunks])
    except EmbeddingError as exc:
        # 接口超时、限流、5xx 都可能是暂时性的；维度不对则重试也没用，但 EmbeddingError 不区分，
        # 交给"最多 3 次"兜底（维度错误在 3 次后以明确的消息失败）
        raise RetryableIngestError(str(exc)) from exc
    except ValueError as exc:
        # 空文本：切分器不会产生空 chunk，出现说明有缺陷，重试没有意义
        raise PermanentIngestError("内部错误：切分产生了空文本") from exc

    if len(vectors) != len(chunks):
        raise RetryableIngestError(f"向量化返回 {len(vectors)} 条，期望 {len(chunks)} 条")

    logger.info(
        "向量化完成：%d 条，总耗时 %.0fms", len(vectors), (time.perf_counter() - started) * 1000
    )
    return [ChunkRow(c, v, t) for c, v, t in zip(chunks, vectors, tokens, strict=True)]
