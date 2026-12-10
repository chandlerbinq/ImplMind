"""问答产生的事件，及其 SSE 文本格式（ARCHITECTURE.md 5.5）。

事件先表示成普通对象，由 sse.py 序列化：问答编排只关心"发生了什么"，不关心线上的文本格式，
测试也可以直接比较对象。
"""

import json
from dataclasses import dataclass


@dataclass(frozen=True)
class TokenEvent:
    text: str


@dataclass(frozen=True)
class CitationsEvent:
    items: list[dict]


@dataclass(frozen=True)
class DoneEvent:
    # 模型接口没有返回用量时为 None（不是 0：0 会被统计成"没有花费"）
    prompt_tokens: int | None
    completion_tokens: int | None
    latency_ms: int


@dataclass(frozen=True)
class ErrorEvent:
    code: int
    message: str


ChatEvent = TokenEvent | CitationsEvent | DoneEvent | ErrorEvent


def event_name(event: ChatEvent) -> str:
    return {
        TokenEvent: "token",
        CitationsEvent: "citations",
        DoneEvent: "done",
        ErrorEvent: "error",
    }[type(event)]


def event_data(event: ChatEvent) -> dict:
    match event:
        case TokenEvent(text):
            return {"text": text}
        case CitationsEvent(items):
            return {"items": items}
        case DoneEvent(prompt_tokens, completion_tokens, latency_ms):
            return {
                "messageId": None,  # 由 Java 在转发 done 时填入
                "usage": {"promptTokens": prompt_tokens, "completionTokens": completion_tokens},
                "latencyMs": latency_ms,
            }
        case ErrorEvent(code, message):
            return {"code": code, "message": message}


def format_sse(event: ChatEvent) -> str:
    """`event: 名称\\ndata: JSON\\n\\n`。JSON 里的换行都被转义，data 始终是单独的一行。"""
    data = json.dumps(event_data(event), ensure_ascii=False, separators=(",", ":"))
    return f"event: {event_name(event)}\ndata: {data}\n\n"
