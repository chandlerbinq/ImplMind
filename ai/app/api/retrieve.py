"""POST /internal/retrieve：在授权的知识库范围内做向量检索（契约见 ARCHITECTURE.md 5.4）。

权限边界由 Java 负责计算（kbIds 是用户当前可访问的知识库），本接口负责**严格按它过滤**：
kbIds 缺失是错误，不是"全部"；空数组是合法的"没有可访问的库"，结果为空。
"""

import logging
import re
from typing import Annotated, Any

import psycopg
from fastapi import APIRouter, Request
from fastapi.encoders import jsonable_encoder
from fastapi.exceptions import RequestValidationError
from fastapi.responses import JSONResponse
from pydantic import BaseModel, BeforeValidator, ConfigDict, Field, StringConstraints
from pydantic.alias_generators import to_camel

from app.core.config import MAX_TOP_K
from app.llm.errors import EmbeddingError
from app.retrieval.service import RetrievalService

logger = logging.getLogger(__name__)

router = APIRouter(prefix="/internal", tags=["internal"])

MAX_QUERY_LENGTH = 2000
MAX_KB_IDS = 200
_MAX_BIGINT = 2**63 - 1  # chunk.kb_id 的列类型是 bigint
_DIGITS = re.compile(r"[1-9][0-9]{0,18}")  # 只接受 ASCII 数字，不接受前导 0、符号、空白、全角数字


def _parse_kb_ids(value: Any) -> list[int]:
    # 校验函数里的错误信息不能包含取值本身：422 响应和日志都不应回显请求内容
    if not isinstance(value, list):
        raise ValueError("kbIds 必须是数组")
    if len(value) > MAX_KB_IDS:
        raise ValueError(f"kbIds 最多 {MAX_KB_IDS} 个")
    parsed: dict[int, None] = {}  # 用 dict 去重并保持顺序
    for item in value:
        if isinstance(item, bool):  # bool 是 int 的子类，True 不能被当作 1
            raise ValueError("kbIds 的元素必须是正整数或纯数字字符串")
        if isinstance(item, int):
            number = item
        elif isinstance(item, str) and _DIGITS.fullmatch(item):
            number = int(item)
        else:
            raise ValueError("kbIds 的元素必须是正整数或纯数字字符串")
        if not 1 <= number <= _MAX_BIGINT:
            raise ValueError("kbIds 的元素超出范围")
        parsed[number] = None
    return list(parsed)


class RetrieveRequest(BaseModel):
    # forbid：字段名拼错（如 kbid）应当立刻失败，而不是被忽略后走默认值
    model_config = ConfigDict(extra="forbid", strict=True, alias_generator=to_camel)

    query: Annotated[
        str, StringConstraints(strip_whitespace=True, min_length=1, max_length=MAX_QUERY_LENGTH)
    ]
    kb_ids: Annotated[list[int], BeforeValidator(_parse_kb_ids)]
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


def sanitized_validation_response(exc: RequestValidationError) -> JSONResponse:
    """422 响应：只说明哪个字段、为什么不合法，不回显请求里的任何值。

    FastAPI 默认会带上 `input`（原始取值）和 `ctx`（可能包含异常对象），这里全部去掉。
    字段名来自接口定义；调用方多传的未知字段，其名字也不回显。
    """
    errors = []
    for error in exc.errors():
        loc = list(error["loc"])
        if error["type"] == "extra_forbidden":
            loc = loc[:-1]
        errors.append({"loc": loc, "msg": error["msg"], "type": error["type"]})
    return JSONResponse(
        status_code=422, content=jsonable_encoder({"detail": "invalid request", "errors": errors})
    )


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
