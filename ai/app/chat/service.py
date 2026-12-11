"""问答编排：检索 → 相关度过滤 → 提示词 → 流式生成 → 引用。

产出的是事件序列（见 events.py），HTTP/SSE 的细节在 api/chat.py。
设计取舍与原因见 docs/adr/0005-chat-contract.md。
"""

import logging
import time
from collections.abc import AsyncIterator, Sequence
from contextlib import aclosing
from typing import Protocol

import psycopg

from app.chat.citations import build_citations
from app.chat.events import ChatEvent, CitationsEvent, DoneEvent, ErrorEvent, TokenEvent
from app.llm.chat import LlmEvent, TokenDelta, Usage
from app.llm.errors import EmbeddingError, LlmError, LlmTimeoutError
from app.prompts.qa import PROMPT_VERSION, HistoryMessage, Reference, build_messages
from app.retrieval.search import RetrievedChunk

logger = logging.getLogger(__name__)

NO_RESULT_TEXT = "知识库中没有找到相关内容"

# 错误码与固定文案（ARCHITECTURE.md 5.2、5.5）。文案不含任何请求内容或异常消息
MODEL_FAILED = ErrorEvent(50002, "模型调用失败")
MODEL_TIMEOUT = ErrorEvent(50002, "模型响应超时")
INTERNAL_ERROR = ErrorEvent(50000, "服务内部错误")


class Retriever(Protocol):
    async def retrieve(self, query: str, kb_ids: Sequence[int]) -> list[RetrievedChunk]: ...


class Generator(Protocol):
    def stream(self, messages: list[dict[str, str]]) -> AsyncIterator[LlmEvent]: ...


class ChatService:
    def __init__(
        self, retrieval: Retriever, llm: Generator, *, relevance_threshold: float = 0.45
    ) -> None:
        self._retrieval = retrieval
        self._llm = llm
        self._threshold = relevance_threshold

    async def answer(
        self, query: str, kb_ids: Sequence[int], history: Sequence[HistoryMessage] = ()
    ) -> AsyncIterator[ChatEvent]:
        """产出 token* → citations → done；任何失败都产出一个 error 后结束，不抛异常。

        不抛异常是因为响应已经开始输出：HTTP 状态码改不了，调用方只能从事件流里知道发生了什么。
        取消（客户端断开）不是失败，CancelledError 照常向上传播。
        """
        started = time.monotonic()
        try:
            # aclosing：消费者在两个事件之间停止读取（客户端断开）时，内层生成器也被确定性地关闭，
            # 否则它持有的大模型连接要等垃圾回收才释放
            async with aclosing(self._answer(query, kb_ids, history, started)) as events:
                async for event in events:
                    yield event
        except EmbeddingError as exc:
            # 异常消息只描述现象（状态码、批次大小），按设计不含请求内容
            logger.warning("问答失败，向量化服务异常：%s", exc)
            yield MODEL_FAILED
        except psycopg.OperationalError as exc:
            logger.warning("问答失败，数据库不可用：%s", type(exc).__name__)
            yield INTERNAL_ERROR
        except LlmTimeoutError as exc:
            logger.warning("问答失败，大模型超时：%s", exc)
            yield MODEL_TIMEOUT
        except LlmError as exc:
            logger.warning("问答失败，大模型调用失败：%s", exc)
            yield MODEL_FAILED
        except Exception:
            logger.exception("问答失败，未预期的异常")
            yield INTERNAL_ERROR

    async def _answer(
        self, query: str, kb_ids: Sequence[int], history: Sequence[HistoryMessage], started: float
    ) -> AsyncIterator[ChatEvent]:
        retrieved = await self._retrieval.retrieve(query, kb_ids)
        relevant = [c for c in retrieved if c.score >= self._threshold]

        if not relevant:
            best = max((c.score for c in retrieved), default=None)
            # 记录最高分：校准阈值时需要知道"没找到"的问题实际得分多少
            logger.info(
                "无相关内容：检索 %d 条，最高分 %s，阈值 %.2f",
                len(retrieved),
                "无" if best is None else f"{best:.3f}",
                self._threshold,
            )
            yield TokenEvent(NO_RESULT_TEXT)
            yield CitationsEvent([])
            yield DoneEvent(0, 0, _elapsed_ms(started))
            return

        references = [
            Reference(i, c.doc_name, c.heading_path, c.page_no, c.content)
            for i, c in enumerate(relevant, start=1)
        ]
        messages = build_messages(query, references, history)

        parts: list[str] = []
        usage: Usage | None = None
        first_token_ms: int | None = None
        # aclosing：消费者中途不再读取（客户端断开）时关闭到大模型的连接，
        # 而不是让它继续生成并计费
        async with aclosing(self._llm.stream(messages)) as stream:
            async for item in stream:
                if isinstance(item, TokenDelta):
                    if first_token_ms is None:
                        first_token_ms = _elapsed_ms(started)
                    parts.append(item.text)
                    yield TokenEvent(item.text)
                elif isinstance(item, Usage):
                    usage = item

        answer = "".join(parts)
        if not answer.strip():
            # 模型正常结束却没有输出任何正文（被内容策略拦截等）：对用户来说就是失败
            logger.warning("大模型返回了空回答")
            yield MODEL_FAILED
            return

        citations = build_citations(answer, relevant)
        latency_ms = _elapsed_ms(started)
        prompt_tokens = usage.prompt_tokens if usage else None
        completion_tokens = usage.completion_tokens if usage else None
        # 先记日志再发出最后的事件：消费者收到 done 后可能立刻断开，生成器会在 yield 处被关闭
        logger.info(
            "问答完成：检索 %d 条，达标 %d 条（阈值 %.2f，最高分 %.3f），引用 %d 条，"
            "首 token %sms，总 %dms，用量 %s/%s，提示词 %s",
            len(retrieved),
            len(relevant),
            self._threshold,
            relevant[0].score,
            len(citations),
            first_token_ms,
            latency_ms,
            prompt_tokens,
            completion_tokens,
            PROMPT_VERSION,
        )
        yield CitationsEvent(citations)
        yield DoneEvent(prompt_tokens, completion_tokens, latency_ms)


def _elapsed_ms(started: float) -> int:
    return round((time.monotonic() - started) * 1000)
