"""应用入口。用工厂函数而不是模块级 app：导入时不读取配置，测试可以传入自己的 Settings。

启动：uvicorn app.main:create_app --factory --host 127.0.0.1 --port 8000
"""

from collections.abc import AsyncIterator
from contextlib import asynccontextmanager

from fastapi import FastAPI, Request
from fastapi.exceptions import RequestValidationError
from fastapi.responses import JSONResponse

from app.api import chat, health, retrieve
from app.api.schemas import sanitized_validation_response
from app.core.config import Settings, get_settings
from app.core.logging import setup_logging
from app.core.middleware import AccessLogMiddleware, InternalTokenMiddleware, TraceIdMiddleware
from app.core.resources import Resources, open_resources


def create_app(settings: Settings | None = None, resources: Resources | None = None) -> FastAPI:
    """resources 为 None 时，服务启动（lifespan）会按配置连接数据库和模型服务，失败则启动失败；
    测试可以传入自己的 Resources，此时不会连接任何外部服务。"""
    settings = settings or get_settings()
    setup_logging(settings.log_level)

    @asynccontextmanager
    async def lifespan(app: FastAPI) -> AsyncIterator[None]:
        if resources is not None:
            yield
            return
        async with open_resources(settings) as opened:
            app.state.retrieval = opened.retrieval
            app.state.chat = opened.chat
            yield
        app.state.retrieval = None
        app.state.chat = None

    # 本服务不对外，也没有人需要看接口文档页：关掉 /docs、/redoc、/openapi.json
    app = FastAPI(
        title="implmind-ai",
        docs_url=None,
        redoc_url=None,
        openapi_url=None,
        lifespan=lifespan,
    )
    # 资源就绪之前（或启动失败后）为 None，接口据此返回 503，而不是在访问属性时抛 500
    app.state.retrieval = resources.retrieval if resources else None
    app.state.chat = resources.chat if resources else None

    @app.exception_handler(RequestValidationError)
    async def _invalid_request(_: Request, exc: RequestValidationError) -> JSONResponse:
        return sanitized_validation_response(exc)

    app.include_router(health.router)
    app.include_router(retrieve.router)
    app.include_router(chat.router)

    # add_middleware 后添加的在外层。请求先后经过：TraceId → AccessLog → InternalToken → 路由。
    # 这样 401 的响应也带 traceId，也会被访问日志记录。
    app.add_middleware(InternalTokenMiddleware, token=settings.internal_token.get_secret_value())
    app.add_middleware(AccessLogMiddleware)
    app.add_middleware(TraceIdMiddleware)
    return app
