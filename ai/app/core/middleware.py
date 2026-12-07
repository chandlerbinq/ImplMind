"""纯 ASGI 中间件。

不用 Starlette 的 BaseHTTPMiddleware：它会缓冲/包装响应体，对 M1 的 SSE 流式响应有已知问题，
纯 ASGI 实现直接透传消息，不影响流式输出。
"""

import hmac
import json
import logging
import re
import time
import uuid

from starlette.types import ASGIApp, Message, Receive, Scope, Send

from app.core.logging import trace_id_var

TRACE_HEADER = "x-trace-id"
TOKEN_HEADER = "x-internal-token"  # noqa: S105  # 这是请求头名称，不是密钥

# 传入的 traceId 会写进日志，属于不可信输入：只接受短的字母数字串，防止日志注入
_VALID_TRACE_ID = re.compile(r"[A-Za-z0-9_-]{1,64}")

logger = logging.getLogger("app.access")


def _header(scope: Scope, name: str) -> str | None:
    for key, value in scope["headers"]:
        if key.decode("latin-1").lower() == name:
            return value.decode("latin-1")
    return None


class TraceIdMiddleware:
    """沿用调用方传入的合法 X-Trace-Id，否则新生成；写入日志上下文并回写响应头。"""

    def __init__(self, app: ASGIApp) -> None:
        self.app = app

    async def __call__(self, scope: Scope, receive: Receive, send: Send) -> None:
        if scope["type"] != "http":
            await self.app(scope, receive, send)
            return

        incoming = _header(scope, TRACE_HEADER)
        trace_id = (
            incoming if incoming and _VALID_TRACE_ID.fullmatch(incoming) else uuid.uuid4().hex[:16]
        )
        token = trace_id_var.set(trace_id)

        async def send_with_trace(message: Message) -> None:
            if message["type"] == "http.response.start":
                headers = [h for h in message.get("headers", []) if h[0].lower() != b"x-trace-id"]
                headers.append((b"x-trace-id", trace_id.encode("ascii")))
                message = {**message, "headers": headers}
            await send(message)

        try:
            await self.app(scope, receive, send_with_trace)
        finally:
            trace_id_var.reset(token)


class AccessLogMiddleware:
    """每个请求一行 JSON 日志：方法、路径、状态码、耗时。只记录路径，不记录查询串和请求头。"""

    def __init__(self, app: ASGIApp) -> None:
        self.app = app

    async def __call__(self, scope: Scope, receive: Receive, send: Send) -> None:
        if scope["type"] != "http":
            await self.app(scope, receive, send)
            return

        start = time.perf_counter()
        status = 500

        async def send_and_capture(message: Message) -> None:
            nonlocal status
            if message["type"] == "http.response.start":
                status = message["status"]
            await send(message)

        try:
            await self.app(scope, receive, send_and_capture)
        finally:
            elapsed_ms = (time.perf_counter() - start) * 1000
            logger.info("%s %s -> %d (%.1fms)", scope["method"], scope["path"], status, elapsed_ms)


class InternalTokenMiddleware:
    """所有 HTTP 请求都必须带正确的 X-Internal-Token，包括健康检查和不存在的路径。

    放在路由之前：未认证的请求拿不到“路径是否存在”这类信息，统一返回 401。
    """

    def __init__(self, app: ASGIApp, token: str) -> None:
        self.app = app
        self._token = token.encode("utf-8")

    async def __call__(self, scope: Scope, receive: Receive, send: Send) -> None:
        if scope["type"] != "http":
            await self.app(scope, receive, send)
            return

        supplied = (_header(scope, TOKEN_HEADER) or "").encode("utf-8")
        # 恒定时间比较，避免通过响应耗时逐字节猜测密钥
        if not hmac.compare_digest(supplied, self._token):
            await self._reject(send)
            return
        await self.app(scope, receive, send)

    @staticmethod
    async def _reject(send: Send) -> None:
        body = json.dumps({"detail": "unauthorized"}).encode("utf-8")
        await send(
            {
                "type": "http.response.start",
                "status": 401,
                "headers": [
                    (b"content-type", b"application/json"),
                    (b"content-length", str(len(body)).encode("ascii")),
                ],
            }
        )
        await send({"type": "http.response.body", "body": body})
