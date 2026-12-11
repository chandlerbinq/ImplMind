"""LLM 流式客户端：用可控时间表的假 SSE 服务模拟接口，不访问网络。"""

import asyncio
import json
import time

import anyio
import httpx
import pytest

from app.core.config import Settings
from app.llm.chat import LlmClient, TokenDelta, Usage
from app.llm.errors import LlmError, LlmTimeoutError

MESSAGES = [{"role": "user", "content": "你好"}]


def sse(payload: dict | str) -> bytes:
    body = payload if isinstance(payload, str) else json.dumps(payload, ensure_ascii=False)
    return f"data: {body}\n\n".encode()


def content_chunk(text: str) -> bytes:
    return sse({"choices": [{"index": 0, "delta": {"content": text}}]})


def reasoning_chunk(text: str) -> bytes:
    return sse({"choices": [{"index": 0, "delta": {"reasoning_content": text, "content": None}}]})


def usage_chunk(prompt: int, completion: int) -> bytes:
    return sse(
        {
            "choices": [],
            "usage": {
                "prompt_tokens": prompt,
                "completion_tokens": completion,
                "total_tokens": prompt + completion,
            },
        }
    )


DONE = sse("[DONE]")


class ScheduledStream(httpx.AsyncByteStream):
    """按时间表发送：每一项是 (发送前等待的秒数, 字节)。"""

    def __init__(self, schedule: list[tuple[float, bytes]]) -> None:
        self._schedule = schedule
        self.closed = False  # 到大模型的连接是否被客户端关闭

    async def __aiter__(self):
        for delay, data in self._schedule:
            if delay:
                await asyncio.sleep(delay)
            yield data

    async def aclose(self) -> None:
        self.closed = True


def make_client(
    schedule=None, *, status: int = 200, on_request=None, streams: list | None = None, **kwargs
) -> LlmClient:
    def handler(request: httpx.Request) -> httpx.Response:
        if on_request:
            on_request(json.loads(request.content))
        if status != 200:
            return httpx.Response(status, json={"error": {"message": "含用户问题：hunter2"}})
        stream = ScheduledStream(schedule or [])
        if streams is not None:
            streams.append(stream)
        return httpx.Response(200, headers={"content-type": "text/event-stream"}, stream=stream)

    return LlmClient(
        base_url="https://llm.test/v1",
        api_key="sk-test-key",
        model="test-model",
        http_client=httpx.AsyncClient(transport=httpx.MockTransport(handler)),
        **kwargs,
    )


async def collect(client: LlmClient):
    return [event async for event in client.stream(MESSAGES)]


async def test_streams_tokens_then_usage() -> None:
    client = make_client(
        [
            (0, content_chunk("首先")),
            (0, content_chunk("检查")),
            (0, usage_chunk(120, 30)),
            (0, DONE),
        ]
    )
    events = await collect(client)
    assert [e.text for e in events if isinstance(e, TokenDelta)] == ["首先", "检查"]
    assert [e for e in events if isinstance(e, Usage)] == [Usage(120, 30)]


async def test_reasoning_content_is_not_forwarded() -> None:
    client = make_client(
        [
            (0, reasoning_chunk("让我想想")),
            (0, reasoning_chunk("先看日志")),
            (0, content_chunk("答案")),
            (0, DONE),
        ]
    )
    events = await collect(client)
    assert [e.text for e in events if isinstance(e, TokenDelta)] == ["答案"]
    assert "想想" not in repr(events)


async def test_empty_content_deltas_are_skipped() -> None:
    client = make_client([(0, content_chunk("")), (0, content_chunk("你好")), (0, DONE)])
    assert [e.text for e in await collect(client) if isinstance(e, TokenDelta)] == ["你好"]


# ---------- 请求参数 ----------


async def test_thinking_is_disabled_by_default() -> None:
    sent = {}
    client = make_client([(0, content_chunk("x")), (0, DONE)], on_request=sent.update)
    await collect(client)
    assert sent["thinking"] == {"type": "disabled"}
    assert sent["stream"] is True
    assert sent["stream_options"] == {"include_usage": True}
    assert sent["model"] == "test-model"


async def test_thinking_parameter_is_omitted_when_enabled() -> None:
    sent = {}
    client = make_client(
        [(0, content_chunk("x")), (0, DONE)], on_request=sent.update, thinking_enabled=True
    )
    await collect(client)
    assert "thinking" not in sent


# ---------- 超时：判定失败的上限（7.3），不是性能目标 ----------


async def test_first_token_timeout() -> None:
    client = make_client([(0.5, content_chunk("太慢了"))], first_token_timeout=0.1, timeout=5)
    started = time.monotonic()
    with pytest.raises(LlmTimeoutError, match="首个正文"):
        await collect(client)
    assert time.monotonic() - started < 0.4  # 在首 token 超时点就放弃，没有等到总超时


async def test_reasoning_phase_counts_toward_first_token_timeout() -> None:
    # 开启思考后，推理片段源源不断但迟迟没有正文：不能因为"收到了数据"就放过
    schedule = [(0.05, reasoning_chunk(str(i))) for i in range(10)] + [(0, content_chunk("答案"))]
    client = make_client(schedule, first_token_timeout=0.2, timeout=5)
    with pytest.raises(LlmTimeoutError, match="首个正文"):
        await collect(client)


async def test_first_token_timeout_does_not_apply_after_first_token() -> None:
    # 首 token 很快，之后每段间隔都超过 first_token_timeout，但总耗时在上限内：应当成功
    schedule = [
        (0, content_chunk("a")),
        (0.15, content_chunk("b")),
        (0.15, content_chunk("c")),
        (0, DONE),
    ]
    client = make_client(schedule, first_token_timeout=0.1, timeout=5)
    assert [e.text for e in await collect(client) if isinstance(e, TokenDelta)] == ["a", "b", "c"]


async def test_total_timeout() -> None:
    schedule = [(0, content_chunk("a"))] + [(0.1, content_chunk("x")) for _ in range(50)]
    client = make_client(schedule, first_token_timeout=5, timeout=0.35)
    got: list[str] = []
    with pytest.raises(LlmTimeoutError, match="总超时"):
        async for event in client.stream(MESSAGES):
            if isinstance(event, TokenDelta):
                got.append(event.text)
    assert 1 <= len(got) < 51  # 已输出的内容保留，之后被截断


# ---------- 错误映射 ----------


@pytest.mark.parametrize("status", [400, 401, 429, 500])
async def test_http_errors_become_llm_error_without_leaking_content(status: int) -> None:
    client = make_client(status=status)
    with pytest.raises(LlmError) as exc_info:
        await collect(client)
    assert str(status) in str(exc_info.value)
    assert "hunter2" not in str(exc_info.value)
    assert "sk-test-key" not in str(exc_info.value)
    assert not isinstance(exc_info.value, LlmTimeoutError)


async def test_failed_requests_are_not_retried() -> None:
    # 流式输出已经交给用户之后重试会造成内容重复，所以 SDK 层不重试
    calls = []
    client = make_client(status=503, on_request=calls.append)
    with pytest.raises(LlmError):
        await collect(client)
    assert len(calls) == 1


async def test_connection_error_becomes_llm_error() -> None:
    def handler(request: httpx.Request) -> httpx.Response:
        raise httpx.ConnectError("boom")

    client = LlmClient(
        base_url="https://llm.test/v1",
        api_key="k",
        model="m",
        http_client=httpx.AsyncClient(transport=httpx.MockTransport(handler)),
    )
    with pytest.raises(LlmError, match="APIConnectionError"):
        await collect(client)


async def test_closing_early_releases_the_upstream_connection() -> None:
    # 前端断开时消费方会提前停止迭代。必须关闭到大模型的连接，否则模型还在白白生成并计费
    streams: list[ScheduledStream] = []
    client = make_client(
        [(0, content_chunk("a")), (0, content_chunk("b")), (5, content_chunk("c"))], streams=streams
    )
    agen = client.stream(MESSAGES)
    assert await anext(agen) == TokenDelta("a")
    assert streams[0].closed is False  # 还在读的时候连接是开着的

    await asyncio.wait_for(agen.aclose(), timeout=1)  # 不抛异常、不挂起

    assert streams[0].closed is True


async def test_stream_is_closed_after_normal_completion_and_after_timeout() -> None:
    streams: list[ScheduledStream] = []
    await collect(make_client([(0, content_chunk("a")), (0, DONE)], streams=streams))
    assert streams[0].closed is True

    streams.clear()
    slow = make_client([(0.5, content_chunk("x"))], streams=streams, first_token_timeout=0.05)
    with pytest.raises(LlmTimeoutError):
        await collect(slow)
    assert streams[0].closed is True  # 超时放弃时也要释放连接


# ---------- 配置 ----------


def test_from_settings_requires_key_and_model() -> None:
    base = dict(internal_token="a" * 32, _env_file=None)
    with pytest.raises(LlmError, match="LLM_API_KEY"):
        LlmClient.from_settings(Settings(**base))  # type: ignore[arg-type]
    with pytest.raises(LlmError, match="LLM_MODEL"):
        LlmClient.from_settings(Settings(llm_api_key="sk-x", **base))  # type: ignore[arg-type]


def test_from_settings_uses_configured_timeouts() -> None:
    client = LlmClient.from_settings(
        Settings(  # type: ignore[call-arg]
            internal_token="a" * 32,
            llm_api_key="sk-x",
            llm_model="m",
            llm_timeout_seconds=42,
            llm_first_token_timeout_seconds=7,
            _env_file=None,
        )
    )
    assert (client._total_timeout, client._first_token_timeout) == (42, 7)


async def test_aclose_releases_the_http_connection() -> None:
    client = make_client([(0, DONE)])
    assert not client._client.is_closed()
    await client.aclose()
    assert client._client.is_closed()


# ------------------------------------------------------------------ 真实的 HTTP 连接


async def test_real_connection_is_closed_when_an_anyio_scope_cancels_the_consumer() -> None:
    """用真实的 httpx 和本地 TCP 服务验证：客户端断开（Starlette 用 anyio 的取消范围取消响应任务）
    时，到大模型的连接真的被关闭，服务器端能看到连接断开，而不是模型继续生成。

    取消范围的取消是"电平触发"的，清理代码里的 await 会再次被取消；这个测试确认真实的 httpx/httpcore
    在这种情况下仍然关闭了连接（MockTransport 无法验证这一点）。"""
    server_saw_close = asyncio.Event()

    async def handle(reader: asyncio.StreamReader, writer: asyncio.StreamWriter) -> None:
        head = await reader.readuntil(b"\r\n\r\n")
        length = int(
            next(
                line.split(b":")[1]
                for line in head.split(b"\r\n")
                if line.lower().startswith(b"content-length")
            )
        )
        await reader.readexactly(length)
        payload = content_chunk("甲")
        writer.write(
            b"HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\n"
            b"Transfer-Encoding: chunked\r\n\r\n"
            + f"{len(payload):x}\r\n".encode()
            + payload
            + b"\r\n"
        )
        await writer.drain()
        # 之后模型"停住"。客户端关闭连接时，读取会返回 EOF
        if await reader.read(1) == b"":
            server_saw_close.set()
        writer.close()

    server = await asyncio.start_server(handle, "127.0.0.1", 0)
    port = server.sockets[0].getsockname()[1]
    client = LlmClient(
        base_url=f"http://127.0.0.1:{port}/v1", api_key="sk-test-key", model="test-model"
    )
    try:
        got: list[str] = []

        async def consume() -> None:
            async for event in client.stream(MESSAGES):
                if isinstance(event, TokenDelta):
                    got.append(event.text)

        with anyio.move_on_after(0.5):
            await consume()

        assert got == ["甲"]  # 取消发生在收到第一个片段之后
        await asyncio.wait_for(server_saw_close.wait(), timeout=3)
    finally:
        await client.aclose()
        server.close()
        await server.wait_closed()
