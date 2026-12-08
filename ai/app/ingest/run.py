"""入库 Worker 的进程入口：python -m app.ingest.run

与 API 进程共用同一个镜像、不同的启动命令（ARCHITECTURE.md 10.4）。
启动时先检查必填配置，缺什么就直接退出并说明，不等到第一条消息才暴露。
"""

import asyncio
import logging
import signal
import sys

import redis.asyncio as aioredis
from pydantic import ValidationError

from app.core.config import Settings, get_settings
from app.core.db import create_pool
from app.core.logging import setup_logging
from app.ingest.errors import ConfigurationError
from app.ingest.repository import IngestRepository
from app.ingest.worker import READ_BLOCK_MS, IngestWorker
from app.llm.embedding import EmbeddingClient
from app.llm.errors import EmbeddingError

logger = logging.getLogger(__name__)

EXIT_CONFIG_ERROR = 2


def missing_settings(settings: Settings) -> list[str]:
    """Worker 运行必需、但没有默认值的配置。只返回变量名，不涉及值。"""
    required = {
        "POSTGRES_PASSWORD": settings.postgres_password,
        "REDIS_PASSWORD": settings.redis_password,
        "EMBEDDING_API_KEY": settings.embedding_api_key,
    }
    # 空串也算缺失：REDIS_PASSWORD= 得到的是空串而不是 None。启动即校验是为了早失败，
    # 否则 Worker 会拿空密码去连有密码的服务，到第一次访问才报认证错误
    return [
        name
        for name, value in required.items()
        if value is None or not value.get_secret_value().strip()
    ]


def build_redis(settings: Settings) -> aioredis.Redis:
    return aioredis.Redis(
        host=settings.redis_host,
        port=settings.redis_port,
        password=settings.redis_password.get_secret_value() if settings.redis_password else None,
        decode_responses=True,
        socket_connect_timeout=5,
        # 必须大于阻塞读取的时间，否则每一次 XREADGROUP BLOCK 都会被当成超时
        socket_timeout=READ_BLOCK_MS / 1000 + 10,
        health_check_interval=30,
    )


async def main(settings: Settings) -> None:
    pool = await create_pool(settings, min_size=1, max_size=4)
    redis = build_redis(settings)
    try:
        worker = IngestWorker(
            settings=settings,
            redis=redis,
            repository=IngestRepository(pool),
            embedder=EmbeddingClient.from_settings(settings),
        )

        loop = asyncio.get_running_loop()
        for sig in (signal.SIGTERM, signal.SIGINT):
            # 收到停止信号时不立刻中断：让手头的消息处理完再退出。
            # docker stop 默认 10 秒后强杀。来不及处理完的消息保持未确认，
            # 由其他 Worker 在 10 分钟后回收
            loop.add_signal_handler(sig, worker.stop)

        await worker.run()
    finally:
        await redis.aclose()
        await pool.close()


def run() -> int:
    try:
        settings = get_settings()
    except ValidationError as exc:
        # 只列出出问题的字段名，不输出值
        fields = ", ".join(str(e["loc"][0]) for e in exc.errors() if e["loc"])
        print(f"配置错误，Worker 未启动：{fields}", file=sys.stderr)
        return EXIT_CONFIG_ERROR

    setup_logging(settings.log_level)
    missing = missing_settings(settings)
    if missing:
        logger.error("缺少必填配置，Worker 未启动：%s", ", ".join(missing))
        return EXIT_CONFIG_ERROR
    try:
        EmbeddingClient.from_settings(settings)  # 提前暴露 EMBEDDING_API_KEY 之类的问题
    except EmbeddingError as exc:
        logger.error("配置错误，Worker 未启动：%s", exc)
        return EXIT_CONFIG_ERROR

    try:
        asyncio.run(main(settings))
    except ConfigurationError as exc:
        # 只输出说明本身，不带堆栈：消息已经保证不含密码，且重启后也是同样的结果
        logger.error("配置错误，Worker 退出：%s", exc)
        return EXIT_CONFIG_ERROR
    return 0


if __name__ == "__main__":
    sys.exit(run())
