"""API 进程的资源装配与启动自检：缺配置、pgvector 版本过低都必须让启动失败，且不留下连接。"""

import asyncio

import httpx
import psycopg
import pytest
from pydantic import SecretStr

from app.core import resources as resources_module
from app.core.config import Settings
from app.core.resources import (
    QUERY_EMBEDDING_MAX_RETRIES,
    QUERY_EMBEDDING_TIMEOUT_SECONDS,
    Resources,
    missing_settings,
    open_resources,
)
from app.main import create_app
from app.retrieval.search import PgvectorVersionError
from tests.conftest import TEST_TOKEN

AUTH = {"X-Internal-Token": TEST_TOKEN}


def with_model_config(settings: Settings, key: str = "sk-test-embedding-key") -> Settings:
    """补上嵌入和大模型的必填配置（值是假的：这些测试不会真正调用模型接口）。"""
    return settings.model_copy(
        update={
            "embedding_api_key": SecretStr(key),
            "llm_api_key": SecretStr("sk-test-llm-key"),
            "llm_model": "test-model",
        }
    )


def count_api_connections(conninfo: str) -> int:
    with psycopg.connect(conninfo, autocommit=True) as conn:
        return conn.execute(
            "SELECT count(*) FROM pg_stat_activity WHERE application_name = 'implmind-ai'"
        ).fetchone()[0]


async def wait_for_connection_count(conninfo: str, expected: int, timeout: float = 5) -> int:
    """服务器端回收连接有一点延迟，轮询等待而不是立刻断言。"""
    deadline = asyncio.get_running_loop().time() + timeout
    while True:
        count = count_api_connections(conninfo)
        if count == expected or asyncio.get_running_loop().time() > deadline:
            return count
        await asyncio.sleep(0.05)


# ------------------------------------------------------------------ 必填配置


COMPLETE = dict(
    postgres_password="p", embedding_api_key="k", llm_api_key="l", llm_model="m"
)  # fmt: skip


def settings_with(**overrides) -> Settings:
    return Settings(internal_token=TEST_TOKEN, _env_file=None, **{**COMPLETE, **overrides})  # type: ignore[call-arg]


def test_nothing_is_missing_when_everything_is_set() -> None:
    assert missing_settings(settings_with()) == []


def test_missing_settings_lists_names_only() -> None:
    s = Settings(internal_token=TEST_TOKEN, _env_file=None)  # type: ignore[call-arg]
    assert missing_settings(s) == [
        "POSTGRES_PASSWORD",
        "EMBEDDING_API_KEY",
        "LLM_API_KEY",
        "LLM_MODEL",
    ]


@pytest.mark.parametrize("blank", ["", "   "])
@pytest.mark.parametrize(
    ("field", "name"),
    [
        ("postgres_password", "POSTGRES_PASSWORD"),
        ("embedding_api_key", "EMBEDDING_API_KEY"),
        ("llm_api_key", "LLM_API_KEY"),
        ("llm_model", "LLM_MODEL"),
    ],
)
def test_blank_values_count_as_missing(blank: str, field: str, name: str) -> None:
    assert missing_settings(settings_with(**{field: blank})) == [name]


async def test_startup_fails_with_a_clear_message_when_config_is_missing(
    settings: Settings,
) -> None:
    with pytest.raises(
        RuntimeError, match="POSTGRES_PASSWORD.*EMBEDDING_API_KEY.*LLM_API_KEY.*LLM_MODEL"
    ):
        async with open_resources(settings):
            pytest.fail("不应该启动成功")


async def test_missing_config_message_never_contains_secret_values() -> None:
    s = Settings(internal_token=TEST_TOKEN, postgres_password="pw-ZX9Q-secret", _env_file=None)  # type: ignore[call-arg]
    with pytest.raises(RuntimeError) as exc_info:
        async with open_resources(s):
            pass
    assert "pw-ZX9Q-secret" not in str(exc_info.value)
    assert TEST_TOKEN not in str(exc_info.value)


# ------------------------------------------------------------------ 装配与清理


async def test_resources_are_wired_from_settings(pg_settings: Settings) -> None:
    s = with_model_config(pg_settings).model_copy(
        update={"retrieve_top_k": 7, "hnsw_ef_search": 222}
    )
    async with open_resources(s) as opened:
        service = opened.retrieval
        assert service._default_top_k == 7
        assert service._search._ef_search == 222
        embedder_client = service._embedder._client  # type: ignore[attr-defined]
        # 查询向量化在用户等待的路径上：超时短、只重试一次
        assert embedder_client.timeout == QUERY_EMBEDDING_TIMEOUT_SECONDS == 10
        assert embedder_client.max_retries == QUERY_EMBEDDING_MAX_RETRIES == 1


async def test_chat_service_is_wired_from_settings(pg_settings: Settings) -> None:
    s = with_model_config(pg_settings).model_copy(
        update={
            "relevance_threshold": 0.42,
            "llm_model": "my-model",
            "llm_timeout_seconds": 33,
            "llm_first_token_timeout_seconds": 7,
        }
    )
    async with open_resources(s) as opened:
        chat = opened.chat
        assert chat is not None
        assert chat._threshold == 0.42
        assert chat._retrieval is opened.retrieval  # 问答与检索接口共用同一个检索服务
        llm = chat._llm
        assert (llm._model, llm._total_timeout, llm._first_token_timeout) == ("my-model", 33, 7)


async def test_llm_client_is_closed_on_shutdown(pg_settings: Settings) -> None:
    async with open_resources(with_model_config(pg_settings)) as opened:
        http_client = opened.chat._llm._client  # type: ignore[union-attr]
        assert not http_client.is_closed()
    assert http_client.is_closed()


async def test_startup_failure_midway_releases_what_was_already_opened(
    pg_settings: Settings, pg_container, monkeypatch: pytest.MonkeyPatch
) -> None:
    """LlmClient 创建失败时，先建好的连接池和 Embedding 客户端不能泄漏。"""
    created = {}
    real_from_settings = resources_module.EmbeddingClient.from_settings

    def spy(*args, **kwargs):
        created["embedder"] = real_from_settings(*args, **kwargs)
        return created["embedder"]

    def boom(*args, **kwargs):
        raise RuntimeError("LLM 客户端创建失败")

    monkeypatch.setattr(resources_module.EmbeddingClient, "from_settings", spy)
    monkeypatch.setattr(resources_module.LlmClient, "from_settings", boom)
    conninfo = pg_container.conninfo
    baseline = count_api_connections(conninfo)

    with pytest.raises(RuntimeError, match="LLM 客户端创建失败"):
        async with open_resources(with_model_config(pg_settings)):
            pytest.fail("不应该启动成功")

    assert created["embedder"]._client.is_closed()
    assert await wait_for_connection_count(conninfo, baseline) == baseline


async def test_pool_is_closed_explicitly_on_shutdown(
    pg_settings: Settings, monkeypatch: pytest.MonkeyPatch
) -> None:
    """不依赖垃圾回收：连接池对象如果只是"不再被引用"，连接也会被回收，但那是偶然而不是关闭。"""
    created = []
    real_create_pool = resources_module.create_pool

    async def spy(*args, **kwargs):
        created.append(await real_create_pool(*args, **kwargs))
        return created[-1]

    monkeypatch.setattr(resources_module, "create_pool", spy)
    async with open_resources(with_model_config(pg_settings)):
        assert not created[0].closed
    assert created[0].closed


async def test_connections_are_released_on_shutdown(pg_settings: Settings, pg_container) -> None:
    conninfo = pg_container.conninfo
    baseline = count_api_connections(conninfo)
    async with open_resources(with_model_config(pg_settings)):
        assert count_api_connections(conninfo) > baseline
    assert await wait_for_connection_count(conninfo, baseline) == baseline


async def test_embedding_client_is_closed_on_shutdown(pg_settings: Settings) -> None:
    async with open_resources(with_model_config(pg_settings)) as opened:
        http_client = opened.retrieval._embedder._client  # type: ignore[attr-defined]
        assert not http_client.is_closed()
    assert http_client.is_closed()


async def test_old_pgvector_aborts_startup_and_releases_connections(
    pg_settings: Settings, pg_container, monkeypatch: pytest.MonkeyPatch
) -> None:
    async def too_old(pool):
        raise PgvectorVersionError("pgvector 版本为 0.7.4")

    monkeypatch.setattr(resources_module, "check_pgvector_version", too_old)
    conninfo = pg_container.conninfo
    baseline = count_api_connections(conninfo)

    with pytest.raises(PgvectorVersionError):
        async with open_resources(with_model_config(pg_settings)):
            pytest.fail("不应该启动成功")

    assert await wait_for_connection_count(conninfo, baseline) == baseline


async def test_real_pgvector_passes_the_startup_check(pg_settings: Settings) -> None:
    async with open_resources(with_model_config(pg_settings)) as opened:
        assert opened.retrieval is not None


# ------------------------------------------------------------------ 应用生命周期


async def test_lifespan_makes_retrieval_available_then_withdraws_it(pg_settings: Settings) -> None:
    app = create_app(with_model_config(pg_settings))
    assert app.state.retrieval is None  # 启动之前
    assert app.state.chat is None

    async with app.router.lifespan_context(app):
        assert app.state.retrieval is not None
        assert app.state.chat is not None
        transport = httpx.ASGITransport(app=app)
        async with httpx.AsyncClient(transport=transport, base_url="http://t") as client:
            # 查询为空数组时不会调用 Embedding，所以不需要真实的模型服务也能走通整条链路
            resp = await client.post(
                "/internal/retrieve", json={"query": "q", "kbIds": []}, headers=AUTH
            )
        assert resp.status_code == 200
        assert resp.json() == {"chunks": []}

    assert app.state.retrieval is None  # 关闭之后不再提供服务
    assert app.state.chat is None


async def test_failed_startup_does_not_leave_a_half_ready_app(settings: Settings) -> None:
    app = create_app(settings)  # 缺少 POSTGRES_PASSWORD 等
    with pytest.raises(RuntimeError, match="缺少必填配置"):
        async with app.router.lifespan_context(app):
            pytest.fail("不应该启动成功")
    assert app.state.retrieval is None


async def test_injected_resources_skip_the_lifespan_setup(settings: Settings) -> None:
    sentinel = object()
    chat = object()
    app = create_app(settings, resources=Resources(retrieval=sentinel, chat=chat))  # type: ignore[arg-type]
    async with app.router.lifespan_context(app):  # 没有真实配置，却不会报错
        assert app.state.retrieval is sentinel
        assert app.state.chat is chat


async def test_resources_without_chat_leave_it_unavailable(settings: Settings) -> None:
    app = create_app(settings, resources=Resources(retrieval=object()))  # type: ignore[arg-type]
    assert app.state.chat is None
