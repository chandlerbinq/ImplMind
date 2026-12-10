import asyncio
import logging

import psycopg
import pytest

from app.chat.events import CitationsEvent, DoneEvent, TokenEvent
from app.chat.service import (
    INTERNAL_ERROR,
    MODEL_FAILED,
    MODEL_TIMEOUT,
    NO_RESULT_TEXT,
    ChatService,
)
from app.llm.chat import TokenDelta, Usage
from app.llm.errors import EmbeddingError, LlmError, LlmTimeoutError
from app.prompts.qa import HistoryMessage
from app.retrieval.search import RetrievedChunk

QUERY = "如何安装客户端-ZX9Q-查询"
SECRET = "资料正文-ZX9Q-机密"


def chunk(n: int, score: float, **kwargs) -> RetrievedChunk:
    base = dict(
        chunk_id=100 + n,
        doc_id=10 + n,
        doc_name=f"文档{n}.pdf",
        content=f"{SECRET}{n}",
        heading_path=f"标题{n}",
        page_no=n,
        score=score,
    )
    return RetrievedChunk(**{**base, **kwargs})


class FakeRetrieval:
    def __init__(self, chunks=(), error: Exception | None = None) -> None:
        self._chunks = list(chunks)
        self._error = error
        self.calls: list[tuple] = []

    async def retrieve(self, query, kb_ids):
        self.calls.append((query, list(kb_ids)))
        if self._error:
            raise self._error
        return list(self._chunks)


class FakeLlm:
    """按脚本产出事件；脚本里的异常会在对应位置抛出。记录收到的消息，以及流是否被关闭。"""

    def __init__(self, script) -> None:
        self._script = list(script)
        self.calls: list[list[dict]] = []
        self.closed = False

    async def stream(self, messages):
        self.calls.append(messages)
        try:
            for item in self._script:
                if isinstance(item, BaseException):
                    raise item
                yield item
        finally:
            self.closed = True


DEFAULT_USAGE = Usage(120, 30)


def answer_script(*texts: str, usage: Usage | None = DEFAULT_USAGE):
    return [*(TokenDelta(t) for t in texts), *([usage] if usage else [])]


async def run(service: ChatService, *, query=QUERY, kb_ids=(1,), history=()):
    return [e async for e in service.answer(query, kb_ids, history)]


def make(chunks=(), script=(), *, threshold=0.3, retrieval_error=None):
    retrieval = FakeRetrieval(chunks, retrieval_error)
    llm = FakeLlm(script)
    return ChatService(retrieval, llm, relevance_threshold=threshold), retrieval, llm


# ------------------------------------------------------------------ 正常路径


async def test_streams_tokens_then_citations_then_done() -> None:
    service, _, _ = make(
        [chunk(1, 0.9), chunk(2, 0.8)],
        answer_script("先装依赖", "[1]，再启动。", usage=Usage(120, 30)),
    )
    events = await run(service)

    assert [type(e) for e in events] == [TokenEvent, TokenEvent, CitationsEvent, DoneEvent]
    assert [e.text for e in events[:2]] == ["先装依赖", "[1]，再启动。"]
    assert [i["index"] for i in events[2].items] == [1]  # 只引用被标注的
    done = events[3]
    assert (done.prompt_tokens, done.completion_tokens) == (120, 30)
    assert done.latency_ms >= 0


async def test_citation_marker_split_across_tokens_is_still_recognised() -> None:
    service, _, _ = make([chunk(1, 0.9), chunk(2, 0.8)], answer_script("见资料 [", "2", "]。"))
    events = await run(service)
    assert [i["index"] for i in events[-2].items] == [2]


async def test_without_markers_all_relevant_chunks_are_cited() -> None:
    service, _, _ = make([chunk(1, 0.9), chunk(2, 0.5), chunk(3, 0.1)], answer_script("没有标注"))
    events = await run(service)
    assert [i["index"] for i in events[-2].items] == [1, 2]  # 0.1 低于阈值，不在其中


async def test_missing_usage_is_reported_as_none() -> None:
    service, _, _ = make([chunk(1, 0.9)], answer_script("回答", usage=None))
    done = (await run(service))[-1]
    assert (done.prompt_tokens, done.completion_tokens) == (None, None)


async def test_query_and_scope_are_passed_to_retrieval() -> None:
    service, retrieval, _ = make([chunk(1, 0.9)], answer_script("好"))
    await run(service, kb_ids=(3, 4))
    assert retrieval.calls == [(QUERY, [3, 4])]


# ------------------------------------------------------------------ 相关度阈值


async def test_chunks_below_the_threshold_never_reach_the_prompt() -> None:
    service, _, llm = make([chunk(1, 0.9), chunk(2, 0.29), chunk(3, 0.1)], answer_script("好[1]"))
    await run(service)

    prompt = llm.calls[0][-1]["content"]
    assert f"{SECRET}1" in prompt
    assert f"{SECRET}2" not in prompt
    assert f"{SECRET}3" not in prompt


async def test_threshold_is_inclusive() -> None:
    service, _, llm = make([chunk(1, 0.3)], answer_script("好"), threshold=0.3)
    events = await run(service)
    assert llm.calls  # 恰好等于阈值：保留
    assert isinstance(events[-1], DoneEvent)


async def test_just_below_the_threshold_is_dropped() -> None:
    service, _, llm = make([chunk(1, 0.2999)], answer_script("好"), threshold=0.3)
    events = await run(service)
    assert llm.calls == []
    assert events[0] == TokenEvent(NO_RESULT_TEXT)


async def test_relevant_chunks_are_numbered_from_one_in_score_order() -> None:
    service, _, llm = make([chunk(7, 0.9), chunk(8, 0.2), chunk(9, 0.6)], answer_script("好[2]"))
    events = await run(service)

    prompt = llm.calls[0][-1]["content"]
    assert prompt.index("文档7.pdf") < prompt.index("文档9.pdf")
    assert "<<<资料 1 开始" in prompt and "<<<资料 2 开始" in prompt
    assert "<<<资料 3 开始" not in prompt
    (cited,) = events[-2].items
    assert (cited["index"], cited["docName"]) == (2, "文档9.pdf")  # [2] 对应过滤后的第 2 份


# ------------------------------------------------------------------ 没有相关内容


@pytest.mark.parametrize(
    "chunks",
    [[], [chunk(1, 0.1)], [chunk(1, 0.29), chunk(2, 0.0), chunk(3, -0.2)]],
    ids=["nothing-retrieved", "one-low", "all-low"],
)
async def test_no_relevant_content_short_circuits_without_calling_the_model(chunks) -> None:
    service, _, llm = make(chunks, answer_script("不应该出现"))
    events = await run(service)

    assert events == [TokenEvent(NO_RESULT_TEXT), CitationsEvent([]), events[2]]
    assert isinstance(events[2], DoneEvent)
    assert (events[2].prompt_tokens, events[2].completion_tokens) == (0, 0)
    assert llm.calls == []


def test_the_fixed_text_is_the_documented_one() -> None:
    assert NO_RESULT_TEXT == "知识库中没有找到相关内容"


async def test_no_result_log_reports_the_best_score_but_no_text(
    caplog: pytest.LogCaptureFixture,
) -> None:
    caplog.set_level(logging.DEBUG)
    service, _, _ = make([chunk(1, 0.21), chunk(2, 0.12)], threshold=0.3)
    await run(service)

    text = caplog.text
    assert "无相关内容" in text and "0.210" in text and "0.30" in text
    assert QUERY not in text and SECRET not in text


# ------------------------------------------------------------------ 历史


async def test_history_reaches_the_model_between_system_and_question() -> None:
    history = [HistoryMessage("user", "上个问题"), HistoryMessage("assistant", "上个回答[1]")]
    service, _, llm = make([chunk(1, 0.9)], answer_script("好"))
    await run(service, history=history)

    roles = [m["role"] for m in llm.calls[0]]
    assert roles == ["system", "user", "assistant", "user"]
    assert llm.calls[0][2]["content"] == "上个回答"  # 历史里的 [1] 被去掉
    assert QUERY in llm.calls[0][-1]["content"]


# ------------------------------------------------------------------ 失败：开始输出之前


@pytest.mark.parametrize(
    ("error", "expected"),
    [
        (EmbeddingError("向量化请求失败（APITimeoutError）"), MODEL_FAILED),
        (psycopg.OperationalError("connection refused 机密主机名"), INTERNAL_ERROR),
        (psycopg.errors.QueryCanceled("statement timeout"), INTERNAL_ERROR),
        (RuntimeError(f"内部细节 {SECRET}"), INTERNAL_ERROR),
    ],
    ids=["embedding", "db-down", "db-timeout", "unexpected"],
)
async def test_retrieval_failures_become_error_events(error, expected) -> None:
    service, _, llm = make(retrieval_error=error)
    events = await run(service)

    assert events == [expected]
    assert llm.calls == []


async def test_error_events_never_contain_exception_text() -> None:
    service, _, _ = make(retrieval_error=RuntimeError(f"内部细节 {SECRET} 密码hunter2"))
    (event,) = await run(service)
    assert SECRET not in event.message and "hunter2" not in event.message
    assert event == INTERNAL_ERROR


def test_error_codes_follow_the_documented_table() -> None:
    assert (MODEL_FAILED.code, MODEL_FAILED.message) == (50002, "模型调用失败")
    assert MODEL_TIMEOUT.code == 50002
    assert INTERNAL_ERROR.code == 50000


# ------------------------------------------------------------------ 失败：生成阶段


async def test_model_failure_before_any_token() -> None:
    service, _, _ = make([chunk(1, 0.9)], [LlmError("大模型请求失败（APIConnectionError）")])
    assert await run(service) == [MODEL_FAILED]


async def test_model_timeout_is_reported_as_timeout() -> None:
    service, _, _ = make([chunk(1, 0.9)], [LlmTimeoutError("15 秒内没有收到首个正文片段")])
    assert await run(service) == [MODEL_TIMEOUT]


async def test_failure_mid_stream_keeps_the_tokens_and_ends_with_error() -> None:
    service, _, _ = make(
        [chunk(1, 0.9)], [TokenDelta("先装"), TokenDelta("依赖"), LlmError("大模型请求失败")]
    )
    events = await run(service)

    assert events == [TokenEvent("先装"), TokenEvent("依赖"), MODEL_FAILED]
    assert not any(isinstance(e, (CitationsEvent, DoneEvent)) for e in events)  # error 之后没有别的


async def test_timeout_mid_stream_ends_with_timeout_error() -> None:
    service, _, _ = make([chunk(1, 0.9)], [TokenDelta("先装"), LlmTimeoutError("生成超过总超时")])
    assert (await run(service))[-1] == MODEL_TIMEOUT


@pytest.mark.parametrize("script", [[], [Usage(10, 0)], [TokenDelta(""), TokenDelta("  \n")]])
async def test_empty_answer_is_a_failure_not_an_empty_success(script) -> None:
    service, _, _ = make([chunk(1, 0.9)], script)
    events = await run(service)
    assert events[-1] == MODEL_FAILED
    assert not any(isinstance(e, (CitationsEvent, DoneEvent)) for e in events)


# ------------------------------------------------------------------ 取消与资源


async def test_closing_the_stream_early_closes_the_model_stream() -> None:
    """客户端中途断开：到大模型的流必须被关闭，不能继续生成。"""
    service, _, llm = make([chunk(1, 0.9)], answer_script("甲", "乙", "丙"))
    events = service.answer(QUERY, [1])
    first = await anext(events)
    assert first == TokenEvent("甲")
    assert not llm.closed

    await events.aclose()

    assert llm.closed


async def test_cancellation_is_not_converted_into_an_error_event() -> None:
    gate = asyncio.Event()

    class SlowLlm(FakeLlm):
        async def stream(self, messages):
            self.calls.append(messages)
            try:
                await gate.wait()  # 一直等待，直到被取消
                yield TokenDelta("不会到达")
            finally:
                self.closed = True

    llm = SlowLlm([])
    service = ChatService(FakeRetrieval([chunk(1, 0.9)]), llm)
    collected: list = []

    async def consume():
        async for e in service.answer(QUERY, [1]):
            collected.append(e)

    task = asyncio.create_task(consume())
    await asyncio.sleep(0.05)
    task.cancel()
    with pytest.raises(asyncio.CancelledError):
        await task

    assert collected == []  # 没有 error 事件
    assert llm.closed


# ------------------------------------------------------------------ 日志


async def test_completion_log_has_numbers_but_no_text(caplog: pytest.LogCaptureFixture) -> None:
    caplog.set_level(logging.DEBUG)
    service, _, _ = make([chunk(1, 0.9), chunk(2, 0.5)], answer_script("回答内容-ZX9Q", "[1]"))
    await run(service)

    text = caplog.text
    (line,) = [r.getMessage() for r in caplog.records if "问答完成" in r.getMessage()]
    for fragment in (
        "检索 2 条",
        "达标 2 条",
        "阈值 0.30",
        "最高分 0.900",
        "引用 1 条",
        "120/30",
        "qa-v1",
    ):
        assert fragment in line, line
    for secret in (QUERY, SECRET, "回答内容-ZX9Q"):
        assert secret not in text


async def test_completion_is_logged_even_if_the_consumer_stops_before_done(
    caplog: pytest.LogCaptureFixture,
) -> None:
    """收到 citations 后消费者可能立刻断开，生成器会在 yield 处被关闭：日志必须已经写出。"""
    caplog.set_level(logging.INFO)
    service, _, _ = make([chunk(1, 0.9)], answer_script("回答"))
    events = service.answer(QUERY, [1])
    async for event in events:
        if isinstance(event, CitationsEvent):
            break
    await events.aclose()

    assert any("问答完成" in r.getMessage() for r in caplog.records)


async def test_failure_logs_do_not_contain_text(caplog: pytest.LogCaptureFixture) -> None:
    caplog.set_level(logging.DEBUG)
    for error in (EmbeddingError("向量化请求失败"), RuntimeError("内部出错")):
        service, _, _ = make(retrieval_error=error)
        await run(service)
    llm_service, _, _ = make(
        [chunk(1, 0.9)], [TokenDelta("回答内容-ZX9Q"), LlmError("大模型请求失败")]
    )
    await run(llm_service)

    assert "问答失败" in caplog.text
    assert "回答内容-ZX9Q" not in caplog.text
    assert SECRET not in caplog.text
    assert QUERY not in caplog.text
