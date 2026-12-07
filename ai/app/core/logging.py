"""JSON 日志：字段 timestamp, level, service, traceId, message（ARCHITECTURE.md 第 11 节）。"""

import json
import logging
import sys
from contextvars import ContextVar
from datetime import UTC, datetime

SERVICE_NAME = "implmind-ai"
_NOISY_HTTP_LOGGERS = ("httpx", "httpx2", "httpcore")

# 当前请求的 traceId。用 ContextVar 而不是全局变量：并发请求各自独立，
# 且会随 asyncio 任务和 to_thread 自动传递。
trace_id_var: ContextVar[str | None] = ContextVar("trace_id", default=None)


class JsonFormatter(logging.Formatter):
    def format(self, record: logging.LogRecord) -> str:
        payload = {
            "timestamp": datetime.fromtimestamp(record.created, tz=UTC).isoformat(),
            "level": record.levelname,
            "service": SERVICE_NAME,
            "traceId": trace_id_var.get(),
            "message": record.getMessage(),
            "logger": record.name,
        }
        if record.exc_info:
            payload["exception"] = self.formatException(record.exc_info)
        return json.dumps(payload, ensure_ascii=False)


def setup_logging(level: str = "INFO") -> None:
    handler = logging.StreamHandler(sys.stdout)
    handler.setFormatter(JsonFormatter())
    root = logging.getLogger()
    root.handlers[:] = [handler]
    root.setLevel(level.upper())
    # uvicorn 的访问日志会带上完整 URL，格式也不是 JSON；改由 AccessLogMiddleware 统一输出
    logging.getLogger("uvicorn.access").disabled = True
    for name in ("uvicorn", "uvicorn.error"):
        logging.getLogger(name).handlers.clear()
        logging.getLogger(name).propagate = True
    # HTTP 客户端库在 INFO 级别会记录完整请求 URL。M1 起调用模型 API（openai SDK 基于 httpx），
    # URL 里可能带有用户问题或密钥相关参数，所以只保留 WARNING 及以上。
    for name in _NOISY_HTTP_LOGGERS:
        logging.getLogger(name).setLevel(logging.WARNING)
