"""数据库连接池。需要真实 PostgreSQL（pgvector 镜像），表结构来自 Java 的 Flyway 脚本。"""

import pytest
from psycopg import sql
from psycopg.pq import TransactionStatus

from app.core.config import Settings
from app.core.db import APPLICATION_NAME, build_conninfo, create_pool
from tests.conftest import TEST_TOKEN


async def test_pool_connects_and_reports_application_name(pool) -> None:
    async with pool.connection() as conn:
        row = await (await conn.execute("SHOW application_name")).fetchone()
    assert row[0] == APPLICATION_NAME


async def test_connection_is_handed_out_outside_a_transaction(pool) -> None:
    # 配置阶段（注册 pgvector 类型）会发出查询，必须在交出连接前提交，
    # 否则调用方拿到的是"事务中"的连接
    async with pool.connection() as conn:
        assert conn.pgconn.transaction_status == TransactionStatus.IDLE


async def test_vector_roundtrip_with_1024_dimensions(pool) -> None:
    vector = [0.25] * 1024
    async with pool.connection() as conn:
        row = await (await conn.execute("SELECT %s::vector(1024)", (vector,))).fetchone()
    # 读出来是 pgvector 的 Vector 对象，不是 list；用 to_list() 取值
    values = row[0].to_list()
    assert len(values) == 1024
    assert values[0] == pytest.approx(0.25)


async def test_wrong_vector_dimension_is_rejected_by_database(pool) -> None:
    # 列类型是 vector(1024)：即使应用层漏检，数据库也会拒绝
    async with pool.connection() as conn:
        with pytest.raises(Exception, match="1024"):
            await conn.execute("SELECT %s::vector(1024)", ([0.1] * 768,))


async def test_schema_comes_from_flyway_scripts(pool) -> None:
    async with pool.connection() as conn:
        rows = await (
            await conn.execute(
                "SELECT table_name FROM information_schema.tables WHERE table_schema = 'public'"
            )
        ).fetchall()
    assert {"chunk", "document", "ingest_task", "knowledge_base"} <= {r[0] for r in rows}


async def test_queries_are_parameterized(pool) -> None:
    # 参数化：恶意字符串只会被当作值，不会改变语句结构
    evil = "x'; DROP TABLE chunk; --"
    async with pool.connection() as conn:
        rows = await (
            await conn.execute("SELECT count(*) FROM knowledge_base WHERE name = %s", (evil,))
        ).fetchone()
        assert rows[0] == 0
        exists = await (await conn.execute("SELECT to_regclass('public.chunk')")).fetchone()
    assert exists[0] == "chunk"


def test_conninfo_requires_the_service_password_by_default() -> None:
    settings = Settings(internal_token=TEST_TOKEN, _env_file=None)  # type: ignore[call-arg]
    with pytest.raises(RuntimeError, match="AI_DB_PASSWORD"):
        build_conninfo(settings)


def test_the_owner_connection_must_be_asked_for_and_needs_its_own_password() -> None:
    # 只配了属主口令：服务连接仍然缺 AI_DB_PASSWORD，不会悄悄退回去用属主账号
    only_owner = Settings(  # type: ignore[call-arg]
        internal_token=TEST_TOKEN, postgres_password="owner-pw", _env_file=None
    )
    with pytest.raises(RuntimeError, match="AI_DB_PASSWORD"):
        build_conninfo(only_owner)
    assert "owner-pw" in build_conninfo(only_owner, owner=True)

    only_service = Settings(  # type: ignore[call-arg]
        internal_token=TEST_TOKEN, ai_db_password="service-pw", _env_file=None
    )
    with pytest.raises(RuntimeError, match="POSTGRES_PASSWORD"):
        build_conninfo(only_service, owner=True)


def test_the_service_and_the_owner_connect_as_different_users() -> None:
    from psycopg.conninfo import conninfo_to_dict

    settings = Settings(  # type: ignore[call-arg]
        internal_token=TEST_TOKEN,
        postgres_user="owner_user",
        postgres_password="owner-pw",
        ai_db_password="service-pw",
        _env_file=None,
    )

    service = conninfo_to_dict(build_conninfo(settings))
    owner = conninfo_to_dict(build_conninfo(settings, owner=True))

    assert (service["user"], service["password"]) == ("implmind_ai", "service-pw")
    assert (owner["user"], owner["password"]) == ("owner_user", "owner-pw")


def test_conninfo_escapes_special_characters_in_password() -> None:
    from psycopg.conninfo import conninfo_to_dict

    awkward = "p@ss w'o\\rd=1"
    settings = Settings(  # type: ignore[call-arg]
        internal_token=TEST_TOKEN, ai_db_password=awkward, postgres_password=awkward, _env_file=None
    )

    for owner in (False, True):
        parsed = conninfo_to_dict(build_conninfo(settings, owner=owner))
        assert parsed["password"] == awkward  # 往返后与原值一致，没有被截断或误解析
        assert parsed["application_name"] == APPLICATION_NAME


async def test_create_pool_fails_fast_when_database_unreachable(pg_settings: Settings) -> None:
    bad = pg_settings.model_copy(update={"postgres_port": 1})
    with pytest.raises(Exception):  # noqa: B017  连接被拒绝或超时，具体类型随平台而异
        await create_pool(bad)


async def test_identifiers_can_be_composed_safely() -> None:
    # 提醒：表名、列名不能用参数传递；需要动态标识符时必须用 sql.Identifier，不能拼字符串
    query = sql.SQL("SELECT * FROM {}").format(sql.Identifier("chunk; DROP TABLE x"))
    assert '"chunk; DROP TABLE x"' in query.as_string()
