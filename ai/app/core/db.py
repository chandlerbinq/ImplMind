"""PostgreSQL 连接池（psycopg 3，异步）。

本服务不使用 ORM，SQL 显式书写，全部参数化（ARCHITECTURE.md 第 3 节、第 8 节）。
表结构只由 Java 侧 Flyway 管理，这里不建表、不改表。
"""

from pgvector.psycopg import register_vector_async
from psycopg import AsyncConnection
from psycopg.conninfo import make_conninfo
from psycopg_pool import AsyncConnectionPool

from app.core.config import Settings

APPLICATION_NAME = "implmind-ai"


def build_conninfo(settings: Settings, *, owner: bool = False) -> str:
    """连接串。默认是服务账号（受限的 implmind_ai）；``owner=True`` 用属主账号，只给开发工具用。

    属主要显式写出来：调用点一眼就能看出这里在用高权限账号。
    """
    if owner:
        user, password, variable = (
            settings.postgres_user,
            settings.postgres_password,
            "POSTGRES_PASSWORD",
        )
    else:
        user, password, variable = (
            settings.ai_db_user,
            settings.ai_db_password,
            "AI_DB_PASSWORD",
        )
    if password is None:
        raise RuntimeError(f"未配置 {variable}")
    # make_conninfo 对特殊字符做正确转义，不把密码拼进 URL
    return make_conninfo(
        host=settings.postgres_host,
        port=settings.postgres_port,
        dbname=settings.postgres_db,
        user=user,
        password=password.get_secret_value(),
        application_name=APPLICATION_NAME,
    )


async def _configure(conn: AsyncConnection) -> None:
    # 让 vector 类型与 Python 的 list/numpy 互转。要求库里已有 vector 扩展（由 Flyway V1 创建）
    await register_vector_async(conn)
    # 配置阶段发出的查询会开启事务；提交掉，否则连接会以"事务中"的状态交给调用方
    await conn.commit()


async def create_pool(
    settings: Settings, *, owner: bool = False, min_size: int = 1, max_size: int = 10
) -> AsyncConnectionPool:
    pool = AsyncConnectionPool(
        build_conninfo(settings, owner=owner),
        min_size=min_size,
        max_size=max_size,
        configure=_configure,
        open=False,
    )
    await pool.open(wait=True, timeout=15)
    return pool
