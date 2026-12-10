"""POST /internal/retrieve：在授权的知识库范围内做向量检索（契约见 ARCHITECTURE.md 5.4）。

权限边界由 Java 负责计算（kbIds 是用户当前可访问的知识库），本接口负责**严格按它过滤**：
kbIds 缺失是错误，不是"全部"；空数组是合法的"没有可访问的库"，结果为空。
"""

import logging
from typing import Any

import psycopg
from fastapi import APIRouter, Request
from fastapi.responses import JSONResponse
from pydantic import BaseModel, ConfigDict, Field
from pydantic.alias_generators import to_camel

from app.api.schemas import KbIdList, QueryText
from app.core.config import MAX_TOP_K
from app.llm.errors import EmbeddingError
from app.retrieval.service import RetrievalService

logger = logging.getLogger(__name__)

router = APIRouter(prefix="/internal", tags=["internal"])


class RetrieveRequest(BaseModel):
    # forbid：字段名拼错（如 kbid）应当立刻失败，而不是被忽略后走默认值
    model_config = ConfigDict(extra="forbid", strict=True, alias_generator=to_camel)

    query: QueryText
    kb_ids: KbIdList
    top_k: int | None = Field(default=None, ge=1, le=MAX_TOP_K)


class ChunkOut(BaseModel):
    model_config = ConfigDict(alias_generator=to_camel, populate_by_name=True)

    chunk_id: str  # ID 以字符串返回，避免前端 JavaScript 的数字精度问题（5.5）
    doc_id: str
    doc_name: str
    content: str
    heading_path: str | None
    page_no: int | None
    score: float


class RetrieveResponse(BaseModel):
    chunks: list[ChunkOut]


@router.post("/retrieve", response_model=RetrieveResponse)
async def retrieve(body: RetrieveRequest, request: Request) -> Any:
    service: RetrievalService | None = getattr(request.app.state, "retrieval", None)
    if service is None:
        return JSONResponse(status_code=503, content={"detail": "service not ready"})

    try:
        chunks = await service.retrieve(body.query, body.kb_ids, body.top_k)
    except EmbeddingError as exc:
        # EmbeddingError 的消息只描述现象（状态码、批次大小），不含请求内容，可以记录
        logger.warning("检索失败，向量化服务异常：%s", exc)
        return JSONResponse(status_code=502, content={"detail": "embedding service failed"})
    except psycopg.OperationalError as exc:
        # 连接失败、连接池耗尽（PoolTimeout）、语句超时（QueryCanceled）都属于这一类
        logger.warning("检索失败，数据库不可用：%s：%s", type(exc).__name__, exc)
        return JSONResponse(status_code=503, content={"detail": "database unavailable"})

    return RetrieveResponse(
        chunks=[
            ChunkOut(
                chunk_id=str(c.chunk_id),
                doc_id=str(c.doc_id),
                doc_name=c.doc_name,
                content=c.content,
                heading_path=c.heading_path,
                page_no=c.page_no,
                score=c.score,
            )
            for c in chunks
        ]
    )
