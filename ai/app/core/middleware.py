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


async def _send_json(send: Send, status: int, payload: dict[str, str]) -> None:
    body = json.dumps(payload).encode("utf-8")
    await send(
        {
            "type": "http.response.start",
            "status": status,
            "headers": [
                (b"content-type", b"application/json"),
                (b"content-length", str(len(body)).encode("ascii")),
            ],
        }
    )
    await send({"type": "http.response.body", "body": body})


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
    """每个请求一行 JSON 日志：方法、路径、状态码、耗时。只记录路径，不记录查询串和请求头。

    同时兜住未处理的异常。Starlette 的 ServerErrorMiddleware 在所有自定义中间件的最外层，
    异常如果一路抛到那里，TraceIdMiddleware 已经退出、ContextVar 已复位，500 响应没有 traceId，
    traceback 日志里的 traceId 也是空的。在这里（仍处于 traceId 的作用范围内）处理，
    出问题时才能用 traceId 把 Java 日志和 Python traceback 对上。
    """

    def __init__(self, app: ASGIApp) -> None:
        self.app = app

    async def __call__(self, scope: Scope, receive: Receive, send: Send) -> None:
        if scope["type"] != "http":
            await self.app(scope, receive, send)
            return

        start = time.perf_counter()
        status: int | None = None  # 由实际发出的响应决定，不预设默认值
        response_started = False

        async def send_and_capture(message: Message) -> None:
            nonlocal status, response_started
            if message["type"] == "http.response.start":
                status = message["status"]
                response_started = True
            await send(message)

        try:
            await self.app(scope, receive, send_and_capture)
        except Exception:
            logger.exception("未处理的异常：%s %s", scope["method"], scope["path"])
            if response_started:
                # 响应已经发出一部分（如流式输出中途出错），无法再改状态码，交给服务器断开连接
                raise
            await _send_json(send_and_capture, 500, {"detail": "internal server error"})
        finally:
            elapsed_ms = (time.perf_counter() - start) * 1000
            # 正常路径或兜底的 500 都会发出响应；只有响应已开始后又抛异常才会走 raise，
            # 此时 status 是已发出的那个。从未发出响应（理论上不会发生）记为 500。
            logged_status = status if status is not None else 500
            logger.info(
                "%s %s -> %d (%.1fms)", scope["method"], scope["path"], logged_status, elapsed_ms
            )


class InternalTokenMiddleware:
    """所有 HTTP 和 WebSocket 请求都必须带正确的 X-Internal-Token，包括健康检查和不存在的路径。

    放在路由之前：未认证的请求拿不到“路径是否存在”这类信息，统一拒绝。

    默认拒绝：只有 lifespan（服务器自己的启动/关闭事件，不是客户端请求）直接放行，
    其余类型都必须通过 token 校验。以后新增 WebSocket 路由或换用支持 WebSocket 的服务器，
    也不会让内部接口无声失去保护。
    """

    def __init__(self, app: ASGIApp, token: str) -> None:
        self.app = app
        self._token = token.encode("utf-8")

    async def __call__(self, scope: Scope, receive: Receive, send: Send) -> None:
        scope_type = scope["type"]
        if scope_type == "lifespan":
            await self.app(scope, receive, send)
            return

        supplied = (_header(scope, TOKEN_HEADER) or "").encode("utf-8")
        # 恒定时间比较，避免通过响应耗时逐字节猜测密钥
        if scope_type in ("http", "websocket") and hmac.compare_digest(supplied, self._token):
            await self.app(scope, receive, send)
            return

        if scope_type == "http":
            await _send_json(send, 401, {"detail": "unauthorized"})
        elif scope_type == "websocket":
            # 握手前关闭：服务器会以 HTTP 403 拒绝升级；code 1008 表示违反策略
            await send({"type": "websocket.close", "code": 1008})
        # 其他未知类型：既不放行也无法响应，直接丢弃
