"""应用入口。用工厂函数而不是模块级 app：导入时不读取配置，测试可以传入自己的 Settings。

启动：uvicorn app.main:create_app --factory --host 127.0.0.1 --port 8000
"""

from fastapi import FastAPI

from app.api import health
from app.core.config import Settings, get_settings
from app.core.logging import setup_logging
from app.core.middleware import AccessLogMiddleware, InternalTokenMiddleware, TraceIdMiddleware


def create_app(settings: Settings | None = None) -> FastAPI:
    settings = settings or get_settings()
    setup_logging(settings.log_level)

    # 本服务不对外，也没有人需要看接口文档页：关掉 /docs、/redoc、/openapi.json
    app = FastAPI(
        title="implmind-ai",
        docs_url=None,
        redoc_url=None,
        openapi_url=None,
    )
    app.include_router(health.router)

    # add_middleware 后添加的在外层。请求先后经过：TraceId → AccessLog → InternalToken → 路由。
    # 这样 401 的响应也带 traceId，也会被访问日志记录。
    app.add_middleware(InternalTokenMiddleware, token=settings.internal_token.get_secret_value())
    app.add_middleware(AccessLogMiddleware)
    app.add_middleware(TraceIdMiddleware)
    return app
