"""例外路径：WebSocket 鉴权，以及未处理异常时的 traceId 与日志（审查 S1、S2）。"""

import json

import pytest
from fastapi import FastAPI, WebSocket
from fastapi.testclient import TestClient
from starlette.websockets import WebSocketDisconnect

from app.core.config import Settings
from app.main import create_app
from tests.conftest import TEST_TOKEN


@pytest.fixture
def app_with_extra_routes(settings: Settings) -> FastAPI:
    """在正式应用上临时挂两个路由：一个 WebSocket，一个会抛未处理异常。"""
    app = create_app(settings)

    @app.websocket("/ws")
    async def ws_endpoint(websocket: WebSocket) -> None:
        await websocket.accept()
        await websocket.send_text("secret-data")
        await websocket.close()

    @app.get("/boom")
    async def boom() -> None:
        raise RuntimeError("db password is hunter2")

    return app


# ---------- S1：WebSocket 也必须鉴权 ----------


def test_websocket_without_token_is_rejected(app_with_extra_routes: FastAPI) -> None:
    client = TestClient(app_with_extra_routes)
    with pytest.raises(WebSocketDisconnect) as exc_info, client.websocket_connect("/ws") as ws:
        ws.receive_text()  # 若鉴权被绕过，会在这里收到 secret-data
    assert exc_info.value.code == 1008


def test_websocket_with_wrong_token_is_rejected(app_with_extra_routes: FastAPI) -> None:
    client = TestClient(app_with_extra_routes)
    with (
        pytest.raises(WebSocketDisconnect) as exc_info,
        client.websocket_connect("/ws", headers={"X-Internal-Token": "wrong"}) as ws,
    ):
        ws.receive_text()
    assert exc_info.value.code == 1008


def test_websocket_with_correct_token_is_accepted(app_with_extra_routes: FastAPI) -> None:
    client = TestClient(app_with_extra_routes)
    with client.websocket_connect("/ws", headers={"X-Internal-Token": TEST_TOKEN}) as ws:
        assert ws.receive_text() == "secret-data"


# ---------- S2：未处理异常 ----------


def test_unhandled_exception_returns_500_with_trace_id_and_no_details(
    app_with_extra_routes: FastAPI,
) -> None:
    client = TestClient(app_with_extra_routes)
    response = client.get(
        "/boom", headers={"X-Internal-Token": TEST_TOKEN, "X-Trace-Id": "from-java-9"}
    )

    assert response.status_code == 500
    assert response.headers["x-trace-id"] == "from-java-9"
    assert response.json() == {"detail": "internal server error"}
    assert "hunter2" not in response.text


def test_unhandled_exception_is_logged_with_trace_id_and_traceback(
    settings: Settings, capsys: pytest.CaptureFixture[str]
) -> None:
    app = create_app(settings)  # 在 capsys 生效后创建，才能捕获日志输出

    @app.get("/boom")
    async def boom() -> None:
        raise RuntimeError("db password is hunter2")

    TestClient(app).get(
        "/boom", headers={"X-Internal-Token": TEST_TOKEN, "X-Trace-Id": "from-java-9"}
    )

    lines = [
        json.loads(line) for line in capsys.readouterr().out.splitlines() if line.startswith("{")
    ]
    errors = [line for line in lines if line["level"] == "ERROR"]
    assert len(errors) == 1
    # traceback 日志必须带上请求的 traceId，才能和 Java 侧的日志对上
    assert errors[0]["traceId"] == "from-java-9"
    assert "RuntimeError" in errors[0]["exception"]

    # 访问日志也要如实记录 500，而不是默认值（只看 INFO 级别的访问日志，排除上面的 ERROR traceback）
    access = [line for line in lines if line["logger"] == "app.access" and line["level"] == "INFO"]
    assert len(access) == 1
    assert "GET /boom -> 500" in access[0]["message"]
    assert access[0]["traceId"] == "from-java-9"
