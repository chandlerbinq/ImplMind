import asyncio
import json
import logging
import re

import pytest
from fastapi.testclient import TestClient
from starlette.types import Receive, Scope, Send

from app.core.config import Settings
from app.core.logging import JsonFormatter, trace_id_var
from app.core.middleware import TraceIdMiddleware
from app.main import create_app
from tests.conftest import TEST_TOKEN


def test_trace_id_is_generated_when_absent(client: TestClient, auth: dict[str, str]) -> None:
    response = client.get("/internal/health", headers=auth)
    assert re.fullmatch(r"[a-f0-9]{16}", response.headers["x-trace-id"])


def test_valid_incoming_trace_id_is_reused(client: TestClient, auth: dict[str, str]) -> None:
    response = client.get("/internal/health", headers={**auth, "X-Trace-Id": "abc-123_XYZ"})
    assert response.headers["x-trace-id"] == "abc-123_XYZ"


@pytest.mark.parametrize("bad", ["bad id!<script>", "a" * 65, ""])
def test_invalid_incoming_trace_id_is_replaced(
    client: TestClient, auth: dict[str, str], bad: str
) -> None:
    response = client.get("/internal/health", headers={**auth, "X-Trace-Id": bad})
    trace_id = response.headers["x-trace-id"]
    assert trace_id != bad
    assert re.fullmatch(r"[a-f0-9]{16}", trace_id)


def test_rejected_requests_also_carry_trace_id(client: TestClient) -> None:
    response = client.get("/internal/health", headers={"X-Trace-Id": "from-java-1"})
    assert response.status_code == 401
    assert response.headers["x-trace-id"] == "from-java-1"


def test_trace_id_is_reset_after_the_request_finishes() -> None:
    """直接驱动中间件，在同一个任务里检查。TestClient 在别的线程跑应用，测不出复位。"""

    async def inner_app(scope: Scope, receive: Receive, send: Send) -> None:
        # 请求处理期间，traceId 必须已经生效
        assert trace_id_var.get() == "req-one"
        await send({"type": "http.response.start", "status": 200, "headers": []})
        await send({"type": "http.response.body", "body": b""})

    async def run() -> tuple[str | None, str | None]:
        async def receive() -> dict:
            return {"type": "http.request"}

        async def send(_message: dict) -> None:
            return None

        scope = {"type": "http", "headers": [(b"x-trace-id", b"req-one")]}
        before = trace_id_var.get()
        await TraceIdMiddleware(inner_app)(scope, receive, send)
        return before, trace_id_var.get()

    before, after = asyncio.run(run())
    assert before is None
    assert after is None  # 去掉中间件里的 reset，这里会得到 "req-one"


def test_consecutive_requests_get_independent_trace_ids(
    client: TestClient, auth: dict[str, str]
) -> None:
    first = client.get("/internal/health", headers={**auth, "X-Trace-Id": "req-one"})
    second = client.get("/internal/health", headers=auth)
    assert first.headers["x-trace-id"] == "req-one"
    assert second.headers["x-trace-id"] != "req-one"


def test_json_formatter_has_documented_fields() -> None:
    record = logging.LogRecord("app.x", logging.WARNING, __file__, 1, "hello %s", ("world",), None)
    token = trace_id_var.set("trace-42")
    try:
        payload = json.loads(JsonFormatter().format(record))
    finally:
        trace_id_var.reset(token)

    # ARCHITECTURE.md 第 11 节：timestamp, level, service, traceId, message
    assert payload["level"] == "WARNING"
    assert payload["service"] == "implmind-ai"
    assert payload["traceId"] == "trace-42"
    assert payload["message"] == "hello world"
    assert payload["timestamp"].endswith("+00:00")


def test_http_client_libraries_do_not_log_request_urls(settings: Settings) -> None:
    create_app(settings)
    for name in ("httpx", "httpx2", "httpcore"):
        assert logging.getLogger(name).getEffectiveLevel() >= logging.WARNING, name


def test_access_log_is_json_with_trace_id_and_never_contains_secrets(
    settings: Settings, capsys: pytest.CaptureFixture[str]
) -> None:
    # create_app 会重建日志处理器，必须在 capsys 生效之后创建，才能捕获到输出
    client = TestClient(create_app(settings))

    client.get(
        "/internal/health?secret_query=do-not-log",
        headers={"X-Internal-Token": TEST_TOKEN, "X-Trace-Id": "log-test-1"},
    )
    client.get("/internal/health", headers={"X-Internal-Token": "wrong-token-value"})

    out = capsys.readouterr().out
    lines = [json.loads(line) for line in out.splitlines() if line.startswith("{")]
    access = [line for line in lines if line["logger"] == "app.access"]

    assert len(access) == 2
    ok, rejected = access
    assert ok["traceId"] == "log-test-1"
    assert "GET /internal/health -> 200" in ok["message"]
    assert "-> 401" in rejected["message"]
    assert rejected["traceId"] is not None

    # 密钥（正确的、错误的）和查询串都不能出现在日志里
    assert TEST_TOKEN not in out
    assert "wrong-token-value" not in out
    assert "do-not-log" not in out
