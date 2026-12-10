"""POST /internal/chat：检索 + 生成，以 SSE 流式返回（契约见 ARCHITECTURE.md 5.4、5.5）。

参数不合法（422）和服务未就绪（503）在开始输出之前返回 JSON；开始输出之后的任何失败都以 SSE 的
`error` 事件返回，HTTP 状态码仍是 200（原因见 docs/adr/0005-chat-contract.md）。
"""

from collections.abc import AsyncIterator
from contextlib import aclosing
from typing import Annotated, Literal

from fastapi import APIRouter, Request
from fastapi.responses import JSONResponse, StreamingResponse
from pydantic import BaseModel, ConfigDict, Field, StringConstraints, field_validator
from pydantic.alias_generators import to_camel
from starlette.types import Receive, Scope, Send

from app.api.schemas import KbIdList, QueryText
from app.chat.events import ChatEvent, format_sse
from app.chat.service import ChatService
from app.prompts.qa import HistoryMessage

router = APIRouter(prefix="/internal", tags=["internal"])

MAX_HISTORY_MESSAGES = 6  # Java 取最近 3 轮（5.4）
MAX_HISTORY_CONTENT_CHARS = 20000  # 只是防止滥用的上限；拼入提示词时会再截断（prompts/qa.py）

SSE_HEADERS = {
    "Cache-Control": "no-cache",
    # 告诉 nginx 不要缓冲这个响应，否则流式输出会被攒成一整块
    "X-Accel-Buffering": "no",
}


class HistoryItem(BaseModel):
    model_config = ConfigDict(extra="forbid", strict=True)

    # 只允许 user 和 assistant：不让调用方通过 history 塞入 system 消息
    role: Literal["user", "assistant"]
    # 空串和纯空白都由下面的校验拒绝，这里只需要限制上限
    content: Annotated[str, StringConstraints(max_length=MAX_HISTORY_CONTENT_CHARS)]

    @field_validator("content")
    @classmethod
    def _not_blank(cls, value: str) -> str:
        if not value.strip():
            raise ValueError("content 不能只有空白")
        return value


class ChatRequest(BaseModel):
    model_config = ConfigDict(extra="forbid", strict=True, alias_generator=to_camel)

    query: QueryText
    kb_ids: KbIdList
    history: list[HistoryItem] = Field(default_factory=list, max_length=MAX_HISTORY_MESSAGES)


class SseResponse(StreamingResponse):
    """流式响应结束时，确定性地关闭产生内容的异步生成器。

    Starlette 在客户端断开时取消发送任务，但不会关闭生成器：如果取消发生在生成器停在 yield 处
    （例如客户端读得慢、发送被卡住），生成器及它持有的大模型连接要等垃圾回收才释放，
    这段时间里模型继续生成并计费。这里在响应结束（无论正常、异常还是被取消）时显式关闭它，
    关闭会沿着 aclosing 逐层传到大模型的连接。已经结束的生成器再关闭是空操作。
    """

    async def __call__(self, scope: Scope, receive: Receive, send: Send) -> None:
        try:
            await super().__call__(scope, receive, send)
        finally:
            await self.body_iterator.aclose()  # type: ignore[attr-defined]


async def _sse_bytes(events: AsyncIterator[ChatEvent]) -> AsyncIterator[bytes]:
    # aclosing：连接断开时 Starlette 会取消这个生成器，确保上游（问答编排、大模型连接）一并关闭
    async with aclosing(events) as stream:
        async for event in stream:
            yield format_sse(event).encode("utf-8")


@router.post("/chat", response_model=None)  # 返回的是响应对象，不需要 FastAPI 再按类型校验
async def chat(body: ChatRequest, request: Request) -> StreamingResponse | JSONResponse:
    service: ChatService | None = getattr(request.app.state, "chat", None)
    if service is None:
        return JSONResponse(status_code=503, content={"detail": "service not ready"})

    history = [HistoryMessage(item.role, item.content) for item in body.history]
    events = service.answer(body.query, body.kb_ids, history)
    return SseResponse(_sse_bytes(events), media_type="text/event-stream", headers=SSE_HEADERS)
