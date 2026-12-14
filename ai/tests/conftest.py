import os
import re
import time
from collections.abc import AsyncIterator, Iterator
from pathlib import Path

import psycopg
import psycopg.sql
import pytest
import pytest_asyncio
import redis.asyncio as aioredis
from fastapi.testclient import TestClient
from psycopg_pool import AsyncConnectionPool
from pydantic import SecretStr
from testcontainers.community.postgres import PostgresContainer
from testcontainers.community.redis import RedisContainer

from app.core.config import Settings
from app.core.db import create_pool
from app.main import create_app

TEST_TOKEN = "test-token-0123456789abcdef"


@pytest.fixture
def settings() -> Settings:
    # _env_file=None：不读取本机仓库根目录的 .env，测试结果与开发者本机配置无关
    return Settings(internal_token=TEST_TOKEN, _env_file=None)  # type: ignore[call-arg]


@pytest.fixture
def client(settings: Settings) -> TestClient:
    return TestClient(create_app(settings))


@pytest.fixture
def auth() -> dict[str, str]:
    return {"X-Internal-Token": TEST_TOKEN}


# ---------------------------------------------------------------------------
# 需要真实 PostgreSQL / Redis 的测试。
#
# 表结构只由 Java 侧的 Flyway 脚本定义（ARCHITECTURE.md 第 4 节）：测试直接读取
# server/src/main/resources/db/migration/V*.sql，不在 Python 里另写一份建表语句。
# ---------------------------------------------------------------------------

MIGRATION_DIR = (
    Path(__file__).resolve().parents[2]
    / "server"
    / "src"
    / "main"
    / "resources"
    / "db"
    / "migration"
)
PG_IMAGE = (
    "pgvector/pgvector:0.8.7-pg18"  # 与 deploy/docker-compose.yml 一致，由 test_image_pins.py 校验
)
REDIS_IMAGE = "redis:7-alpine"
PG_USER, PG_PASSWORD, PG_DB = "test", "test-only-password", "implmind"
# Python 专用的受限角色（Java 的 V2__ai_role.sql 创建，docs/adr/0014）
AI_ROLE, AI_ROLE_PASSWORD = "implmind_ai", "role-test-only-password-0123456789"
# 与 deploy/docker-compose.yml 一致：生产的 Redis 带 --requirepass，测试走同样的认证路径
REDIS_TEST_PASSWORD = "redis-test-only-password"

# 本地没有 Docker 时跳过；CI 里必须真正运行，缺失就失败，不能让覆盖悄悄消失
IN_CI = bool(os.environ.get("CI"))


def _start_or_skip(container):
    try:
        return container.start()
    except Exception as exc:  # noqa: BLE001  docker 不可用、镜像拉取失败等
        if IN_CI:
            raise
        pytest.skip(f"Docker 不可用，跳过需要真实 PostgreSQL/Redis 的测试：{type(exc).__name__}")


def _migrations() -> list[Path]:
    def version(path: Path) -> int:
        match = re.match(r"V(\d+)__", path.name)
        assert match, f"迁移文件名不符合 V<数字>__ 约定：{path.name}"
        return int(match.group(1))

    files = sorted(MIGRATION_DIR.glob("V*.sql"), key=version)
    assert files, f"找不到 Flyway 脚本：{MIGRATION_DIR}"
    return files


@pytest.fixture(scope="session")
def pg_container() -> Iterator[PostgresContainer]:
    container = PostgresContainer(
        PG_IMAGE, username=PG_USER, password=PG_PASSWORD, dbname=PG_DB, driver=None
    )
    _start_or_skip(container)
    try:
        conninfo = psycopg.conninfo.make_conninfo(
            host=container.get_container_host_ip(),
            port=container.get_exposed_port(5432),
            dbname=PG_DB,
            user=PG_USER,
            password=PG_PASSWORD,
        )
        # 官方镜像首次启动会先起一个临时服务器做初始化再重启，就绪日志出现得比真正可连接早，
        # 所以用真实连接轮询
        deadline = time.monotonic() + 60
        while True:
            try:
                with psycopg.connect(conninfo, autocommit=True) as conn:
                    for migration in _migrations():
                        conn.execute(migration.read_text(encoding="utf-8"))
                break
            except psycopg.OperationalError:
                if time.monotonic() > deadline:
                    raise
                time.sleep(0.5)
        container.conninfo = conninfo
        yield container
    finally:
        container.stop()


def _business_tables(conn: psycopg.Connection) -> list[str]:
    rows = conn.execute(
        "SELECT table_name FROM information_schema.tables "
        "WHERE table_schema = 'public' AND table_name <> 'flyway_schema_history'"
    ).fetchall()
    return [r[0] for r in rows]


@pytest.fixture
def pg_conninfo(pg_container: PostgresContainer) -> str:
    """每个测试开始前清空所有业务表并重置自增主键，测试之间互不影响。"""
    with psycopg.connect(pg_container.conninfo, autocommit=True) as conn:
        tables = ", ".join(_business_tables(conn))
        conn.execute(f"TRUNCATE {tables} RESTART IDENTITY CASCADE")
    return pg_container.conninfo


@pytest.fixture
def pg_settings(pg_container: PostgresContainer, pg_conninfo: str) -> Settings:
    return Settings(
        internal_token=TEST_TOKEN,
        postgres_host=pg_container.get_container_host_ip(),
        postgres_port=int(pg_container.get_exposed_port(5432)),
        postgres_db=PG_DB,
        # 属主账号（只有开发工具会用）和服务账号都指向测试容器的账号：这些测试关心的是业务逻辑。
        # 受限角色 implmind_ai 本身的权限，由 test_ai_role.py 专门验证。
        postgres_user=PG_USER,
        postgres_password=PG_PASSWORD,
        ai_db_user=PG_USER,
        ai_db_password=PG_PASSWORD,
        _env_file=None,
    )  # type: ignore[call-arg]


@pytest.fixture(scope="session")
def role_can_log_in(pg_container: PostgresContainer) -> None:
    """Java 启动时会同步口令；测试里由超级用户代做这一步。"""
    with psycopg.connect(pg_container.conninfo, autocommit=True) as conn:
        conn.execute(
            psycopg.sql.SQL("ALTER ROLE {} LOGIN PASSWORD {}").format(
                psycopg.sql.Identifier(AI_ROLE), psycopg.sql.Literal(AI_ROLE_PASSWORD)
            )
        )


@pytest.fixture
def restricted_settings(pg_settings: Settings, role_can_log_in: None) -> Settings:
    """服务账号是受限角色，属主账号仍是测试容器的账号：和生产的配置形状一致。"""
    return pg_settings.model_copy(
        update={"ai_db_user": AI_ROLE, "ai_db_password": SecretStr(AI_ROLE_PASSWORD)}
    )


@pytest_asyncio.fixture
async def pool(pg_settings: Settings) -> AsyncIterator[AsyncConnectionPool]:
    pool = await create_pool(pg_settings, min_size=1, max_size=4)
    try:
        yield pool
    finally:
        await pool.close()


@pytest.fixture(scope="session")
def redis_container() -> Iterator[RedisContainer]:
    container = RedisContainer(REDIS_IMAGE, password=REDIS_TEST_PASSWORD)
    _start_or_skip(container)
    try:
        yield container
    finally:
        container.stop()


@pytest_asyncio.fixture
async def redis_client(redis_container: RedisContainer) -> AsyncIterator[aioredis.Redis]:
    """每个测试一个干净的 Redis：开始前清空所有键，结束后关闭连接。"""
    client = aioredis.Redis(
        host=redis_container.get_container_host_ip(),
        port=int(redis_container.get_exposed_port(6379)),
        password=REDIS_TEST_PASSWORD,
        decode_responses=True,
    )
    await client.flushall()
    try:
        yield client
    finally:
        await client.aclose()
