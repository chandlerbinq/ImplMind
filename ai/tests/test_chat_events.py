import json

import pytest

from app.chat.events import CitationsEvent, DoneEvent, ErrorEvent, TokenEvent, format_sse


def parse(block: str) -> tuple[str, dict]:
    """按 SSE 规范解析一个事件块：返回 (event 名称, data 解析后的 JSON)。"""
    assert block.endswith("\n\n"), "事件必须以空行结束"
    lines = block[:-2].split("\n")
    assert len(lines) == 2, f"每个事件恰好两行：{lines!r}"
    assert lines[0].startswith("event: ") and lines[1].startswith("data: ")
    return lines[0][len("event: ") :], json.loads(lines[1][len("data: ") :])


def test_token_event() -> None:
    assert format_sse(TokenEvent("首先检查")) == 'event: token\ndata: {"text":"首先检查"}\n\n'


def test_citations_event() -> None:
    items = [{"index": 1, "chunkId": "123", "docName": "部署手册.pdf", "pageNo": None}]
    name, data = parse(format_sse(CitationsEvent(items)))
    assert name == "citations"
    assert data == {"items": items}


def test_empty_citations_event_is_still_well_formed() -> None:
    assert parse(format_sse(CitationsEvent([]))) == ("citations", {"items": []})


def test_done_event_matches_the_documented_shape() -> None:
    name, data = parse(format_sse(DoneEvent(1200, 300, 2400)))
    assert name == "done"
    assert data == {
        "messageId": None,
        "usage": {"promptTokens": 1200, "completionTokens": 300},
        "latencyMs": 2400,
    }


def test_missing_usage_is_null_not_zero() -> None:
    _, data = parse(format_sse(DoneEvent(None, None, 10)))
    assert data["usage"] == {"promptTokens": None, "completionTokens": None}


def test_error_event_matches_the_documented_shape() -> None:
    name, data = parse(format_sse(ErrorEvent(50002, "模型调用失败")))
    assert name == "error"
    assert data == {"code": 50002, "message": "模型调用失败"}


@pytest.mark.parametrize(
    "text",
    [
        "第一行\n第二行",
        "windows\r\n换行",
        "回车\r单独",
        "空行\n\n之后",
        'data: {"fake": true}\n\nevent: done',  # 内容里伪造 SSE 字段
        "\u2028行分隔符\u2029段分隔符",
        '引号"和反斜杠\\和制表\t',
        "",
        "表情😀与生僻字𠮷",
    ],
)
def test_token_text_cannot_break_the_event_framing(text: str) -> None:
    block = format_sse(TokenEvent(text))
    name, data = parse(block)  # 解析出恰好两行，说明没有被内容截断或插入事件
    assert name == "token"
    assert data == {"text": text}  # 无损往返
    assert block.count("\n") == 3  # event 行、data 行、空行


def test_non_ascii_is_not_escaped() -> None:
    assert "中文" in format_sse(TokenEvent("中文"))  # 不是 \u4e2d\u6587，省流量也便于排查
