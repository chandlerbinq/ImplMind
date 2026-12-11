"""大模型流式调用：OpenAI 兼容接口，强制首 token 超时和总超时。"""

import asyncio
import logging
import time
from collections.abc import AsyncIterator
from dataclasses import dataclass

import openai

from app.core.config import Settings
from app.llm.errors import LlmError, LlmTimeoutError

logger = logging.getLogger(__name__)


@dataclass(frozen=True)
class TokenDelta:
    """模型输出的一段正文。推理内容（reasoning_content）不属于正文，不会出现在这里。"""

    text: str


@dataclass(frozen=True)
class Usage:
    prompt_tokens: int
    completion_tokens: int


LlmEvent = TokenDelta | Usage


class LlmClient:
    def __init__(
        self,
        *,
        base_url: str,
        api_key: str,
        model: str,
        timeout: float = 60,
        first_token_timeout: float = 15,
        thinking_enabled: bool = False,
        http_client=None,
    ) -> None:
        self._model = model
        self._total_timeout = timeout
        self._first_token_timeout = first_token_timeout
        self._thinking_enabled = thinking_enabled
        # 流式调用不在 SDK 层重试：已经向用户输出了一部分内容时，重试会造成内容重复。
        # 首 token 之前失败的重试策略由上层决定（M1 不重试，直接返回 error 事件）。
        self._client = openai.AsyncOpenAI(
            base_url=base_url,
            api_key=api_key,
            timeout=timeout,
            max_retries=0,
            http_client=http_client,
        )

    @classmethod
    def from_settings(cls, settings: Settings, **overrides) -> "LlmClient":
        if settings.llm_api_key is None:
            raise LlmError("未配置 LLM_API_KEY")
        if not settings.llm_model:
            raise LlmError("未配置 LLM_MODEL")
        return cls(
            base_url=settings.llm_base_url,
            api_key=settings.llm_api_key.get_secret_value(),
            model=settings.llm_model,
            timeout=settings.llm_timeout_seconds,
            first_token_timeout=settings.llm_first_token_timeout_seconds,
            thinking_enabled=settings.llm_thinking_enabled,
            **overrides,
        )

    async def aclose(self) -> None:
        """释放底层的 HTTP 连接。长期运行的 API 进程在关闭时调用。"""
        await self._client.close()

    async def stream(self, messages: list[dict[str, str]]) -> AsyncIterator[LlmEvent]:
        """流式生成。依次产出 TokenDelta，最后（如果接口返回了）产出一条 Usage。

        超时语义（ARCHITECTURE.md 7.3）：首个**正文**片段必须在 first_token_timeout 内到达，
        整个生成必须在 timeout 内完成。这两个是判定失败的上限，不是性能目标。
        """
        started = time.monotonic()
        # 首 token 的截止时间是固定的：从请求开始算起。不能对每个片段单独计时，
        # 否则开启思考后推理片段不断到达会不断重置计时器，首 token 超时形同虚设。
        first_token_deadline = started + self._first_token_timeout
        first_token_at: float | None = None
        extra_body = None if self._thinking_enabled else {"thinking": {"type": "disabled"}}

        try:
            async with asyncio.timeout(self._total_timeout):
                response = await self._client.chat.completions.create(
                    model=self._model,
                    messages=messages,
                    stream=True,
                    stream_options={"include_usage": True},
                    extra_body=extra_body,
                )
                try:
                    chunks = aiter(response)
                    while True:
                        # 首个正文之前（含推理阶段）受固定截止时间约束；之后只受总超时约束
                        wait = (
                            None
                            if first_token_at
                            else max(0.0, first_token_deadline - time.monotonic())
                        )
                        try:
                            chunk = await asyncio.wait_for(anext(chunks), wait)
                        except StopAsyncIteration:
                            break
                        except TimeoutError:
                            raise LlmTimeoutError(
                                f"{self._first_token_timeout:g} 秒内没有收到首个正文片段"
                            ) from None

                        if chunk.usage is not None:
                            yield Usage(
                                prompt_tokens=chunk.usage.prompt_tokens,
                                completion_tokens=chunk.usage.completion_tokens,
                            )
                        for choice in chunk.choices:
                            text = choice.delta.content
                            if text:
                                if first_token_at is None:
                                    first_token_at = time.monotonic()
                                    logger.info(
                                        "首个正文片段：%.0fms", (first_token_at - started) * 1000
                                    )
                                yield TokenDelta(text)
                finally:
                    await response.close()
        except LlmTimeoutError:
            raise
        except TimeoutError:
            raise LlmTimeoutError(f"生成超过总超时 {self._total_timeout:g} 秒") from None
        except openai.OpenAIError as exc:
            # 不使用 str(exc)：部分厂商的错误体会回显请求内容
            status = getattr(exc, "status_code", None)
            raise LlmError(
                f"大模型请求失败（{type(exc).__name__}{f'，HTTP {status}' if status else ''}）"
            ) from exc
