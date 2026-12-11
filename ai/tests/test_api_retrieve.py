"""POST /internal/retrieve：请求校验、权限边界、错误映射、响应格式。

用 httpx 的 ASGITransport 在测试自己的事件循环里调用应用，这样应用和测试共用同一个数据库连接池。
"""

from collections.abc import Callable

import httpx
import psycopg
import pytest
from fastapi import FastAPI
from psycopg_pool import AsyncConnectionPool

from app.core.config import Settings
from app.core.resources import Resources
from app.llm.errors import EmbeddingError
from app.main import create_app
from app.retrieval.search import VectorSearch
from app.retrieval.service import RetrievalService
from tests.conftest import TEST_TOKEN
from tests.db_helpers import add_chunk, seed
from tests.fakes import DIM, FakeEmbedder, mixed_vector, vector_for

AUTH = {"X-Internal-Token": TEST_TOKEN}
URL = "/internal/retrieve"


def build_app(
    settings: Settings, pool: AsyncConnectionPool, embedder: FakeEmbedder | None = None, **kw
) -> FastAPI:
    service = RetrievalService(embedder or FakeEmbedder(), VectorSearch(pool), **kw)
    return create_app(settings, resources=Resources(retrieval=service))


async def call(
    app: FastAPI,
    body: object = None,
    *,
    raw: bytes | None = None,
    headers: dict[str, str] | None = None,
    method: str = "POST",
) -> httpx.Response:
    sent = dict(AUTH if headers is None else headers)
    if raw is not None:
        sent["content-type"] = "application/json"
    transport = httpx.ASGITransport(app=app)
    async with httpx.AsyncClient(transport=transport, base_url="http://test") as client:
        return await client.request(
            method, URL, json=body if raw is None else None, content=raw, headers=sent
        )


@pytest.fixture
def app_factory(settings: Settings, pool: AsyncConnectionPool) -> Callable[..., FastAPI]:
    return lambda embedder=None, **kw: build_app(settings, pool, embedder, **kw)


# ------------------------------------------------------------------ 认证


async def test_missing_token_is_rejected(app_factory) -> None:
    resp = await call(app_factory(), {"query": "q", "kbIds": [1]}, headers={})
    assert resp.status_code == 401


async def test_wrong_token_is_rejected(app_factory) -> None:
    resp = await call(
        app_factory(), {"query": "q", "kbIds": [1]}, headers={"X-Internal-Token": "x"}
    )
    assert resp.status_code == 401


async def test_only_post_is_allowed(app_factory) -> None:
    assert (await call(app_factory(), method="GET")).status_code == 405


# ------------------------------------------------------------------ 正常响应


async def test_response_shape_matches_the_documented_contract(
    app_factory, pool: AsyncConnectionPool
) -> None:
    s = await seed(pool, doc_status="READY", file_name="部署手册.pdf")
    hot = vector_for("怎么部署").index(1.0)
    best = await add_chunk(
        pool, doc_id=s.doc_id, kb_id=s.kb_id, index=0, content="第一段",
        heading_path="部署手册 > 3. 安装", page_no=12, vector=vector_for("怎么部署"),
    )  # fmt: skip
    second = await add_chunk(
        pool, doc_id=s.doc_id, kb_id=s.kb_id, index=1, content="第二段",
        vector=mixed_vector({hot: 3, (hot + 1) % DIM: 4}),
    )  # fmt: skip

    resp = await call(app_factory(), {"query": "怎么部署", "kbIds": [s.kb_id], "topK": 5})

    assert resp.status_code == 200
    assert resp.headers["x-trace-id"]
    assert resp.json() == {
        "chunks": [
            {
                "chunkId": str(best),
                "docId": str(s.doc_id),
                "docName": "部署手册.pdf",
                "content": "第一段",
                "headingPath": "部署手册 > 3. 安装",
                "pageNo": 12,
                "score": 1.0,
            },
            {
                "chunkId": str(second),
                "docId": str(s.doc_id),
                "docName": "部署手册.pdf",
                "content": "第二段",
                "headingPath": None,
                "pageNo": None,
                "score": 0.6,
            },
        ]
    }


async def test_ids_are_json_strings_not_numbers(app_factory, pool: AsyncConnectionPool) -> None:
    s = await seed(pool, doc_status="READY")
    await add_chunk(pool, doc_id=s.doc_id, kb_id=s.kb_id, vector=vector_for("q"))
    (chunk,) = (await call(app_factory(), {"query": "q", "kbIds": [s.kb_id]})).json()["chunks"]
    assert isinstance(chunk["chunkId"], str)
    assert isinstance(chunk["docId"], str)


async def test_top_k_defaults_to_the_configured_value(
    app_factory, pool: AsyncConnectionPool
) -> None:
    s = await seed(pool, doc_status="READY")
    for i in range(6):
        await add_chunk(pool, doc_id=s.doc_id, kb_id=s.kb_id, index=i, vector=vector_for(f"c{i}"))
    app = app_factory(default_top_k=2)

    assert len((await call(app, {"query": "q", "kbIds": [s.kb_id]})).json()["chunks"]) == 2
    assert (
        len((await call(app, {"query": "q", "kbIds": [s.kb_id], "topK": None})).json()["chunks"])
        == 2
    )
    assert (
        len((await call(app, {"query": "q", "kbIds": [s.kb_id], "topK": 4})).json()["chunks"]) == 4
    )


async def test_query_is_trimmed_before_embedding(app_factory, pool: AsyncConnectionPool) -> None:
    s = await seed(pool, doc_status="READY")
    embedder = FakeEmbedder()
    resp = await call(app_factory(embedder), {"query": "  \n怎么部署\t ", "kbIds": [s.kb_id]})
    assert resp.status_code == 200
    assert embedder.calls == [["怎么部署"]]


# ------------------------------------------------------------------ 权限边界


async def test_other_knowledge_bases_are_not_visible(
    app_factory, pool: AsyncConnectionPool
) -> None:
    mine = await seed(pool, doc_status="READY", kb_name="我的")
    other = await seed(pool, doc_status="READY", kb_name="别人的", username="o")
    bait = await add_chunk(
        pool, doc_id=other.doc_id, kb_id=other.kb_id, content="机密", vector=vector_for("q")
    )
    await add_chunk(pool, doc_id=mine.doc_id, kb_id=mine.kb_id, vector=mixed_vector({0: 1}))

    resp = await call(app_factory(), {"query": "q", "kbIds": [mine.kb_id]})

    ids = [c["chunkId"] for c in resp.json()["chunks"]]
    assert str(bait) not in ids
    assert "机密" not in resp.text


async def test_missing_kb_ids_is_rejected_not_treated_as_all(
    app_factory, pool: AsyncConnectionPool
) -> None:
    s = await seed(pool, doc_status="READY")
    await add_chunk(pool, doc_id=s.doc_id, kb_id=s.kb_id, vector=vector_for("q"))
    embedder = FakeEmbedder()

    resp = await call(app_factory(embedder), {"query": "q"})

    assert resp.status_code == 422
    assert "chunks" not in resp.json()
    assert embedder.calls == []


async def test_null_kb_ids_is_rejected(app_factory) -> None:
    assert (await call(app_factory(), {"query": "q", "kbIds": None})).status_code == 422


async def test_empty_kb_ids_returns_nothing_without_embedding(app_factory) -> None:
    embedder = FakeEmbedder()
    resp = await call(app_factory(embedder), {"query": "q", "kbIds": []})
    assert resp.status_code == 200
    assert resp.json() == {"chunks": []}
    assert embedder.calls == []


async def test_kb_ids_may_be_numbers_or_digit_strings_and_are_deduplicated(
    app_factory, pool: AsyncConnectionPool
) -> None:
    s = await seed(pool, doc_status="READY")
    await add_chunk(pool, doc_id=s.doc_id, kb_id=s.kb_id, vector=vector_for("q"))
    ids = [str(s.kb_id), s.kb_id, str(s.kb_id)]
    resp = await call(app_factory(), {"query": "q", "kbIds": ids})
    assert resp.status_code == 200
    assert len(resp.json()["chunks"]) == 1


class RecordingService:
    """记录接口传给服务层的参数，用来验证接口层的解析与归一化（去重、转整数、topK 缺省）。"""

    def __init__(self) -> None:
        self.calls: list[tuple] = []

    async def retrieve(self, query, kb_ids, top_k=None):
        self.calls.append((query, kb_ids, top_k))
        return []


async def test_kb_ids_reach_the_service_as_deduplicated_integers(settings: Settings) -> None:
    recorder = RecordingService()
    app = create_app(settings, resources=Resources(retrieval=recorder))  # type: ignore[arg-type]

    body = {"query": " q ", "kbIds": ["12", 7, 12, "7", 3], "topK": 4}
    assert (await call(app, body)).status_code == 200
    assert (await call(app, {"query": "q", "kbIds": [1]})).status_code == 200

    # 顺序保持首次出现的位置；类型是 int 而不是 str；topK 缺省时交给服务层决定（None）
    assert recorder.calls == [("q", [12, 7, 3], 4), ("q", [1], None)]


@pytest.mark.parametrize(
    "bad",
    [
        0, -1, True, False, 1.5, 1.0, None, "", "0", "-1", "01", " 1", "1 ", "1.0", "abc",
        "٣", "1٣", "１２",
        "1e3", [1], {"a": 1}, 2**63, "9223372036854775808", 10**30,
    ],
    ids=repr,
)  # fmt: skip
async def test_invalid_kb_id_elements_are_rejected(app_factory, bad: object) -> None:
    embedder = FakeEmbedder()
    resp = await call(app_factory(embedder), {"query": "q", "kbIds": [1, bad]})
    assert resp.status_code == 422
    assert embedder.calls == []


@pytest.mark.parametrize("bad", ["1", 1, {"1": 1}, True])
async def test_kb_ids_must_be_a_list(app_factory, bad: object) -> None:
    assert (await call(app_factory(), {"query": "q", "kbIds": bad})).status_code == 422


async def test_number_of_kb_ids_is_capped(app_factory) -> None:
    ok = await call(app_factory(), {"query": "q", "kbIds": list(range(1, 201))})
    too_many = await call(app_factory(), {"query": "q", "kbIds": list(range(1, 202))})
    assert ok.status_code == 200
    assert too_many.status_code == 422


async def test_largest_valid_kb_id_is_accepted(app_factory) -> None:
    resp = await call(app_factory(), {"query": "q", "kbIds": [2**63 - 1]})
    assert resp.status_code == 200


# ------------------------------------------------------------------ 其它参数校验


@pytest.mark.parametrize("top_k", [0, -1, 51, 1000, "5", 5.5, 5.0, True, [5]], ids=repr)
async def test_invalid_top_k_is_rejected(app_factory, top_k: object) -> None:
    resp = await call(app_factory(), {"query": "q", "kbIds": [1], "topK": top_k})
    assert resp.status_code == 422


@pytest.mark.parametrize("top_k", [1, 50])
async def test_top_k_boundaries_are_accepted(app_factory, top_k: int) -> None:
    resp = await call(app_factory(), {"query": "q", "kbIds": [1], "topK": top_k})
    assert resp.status_code == 200


@pytest.mark.parametrize("query", ["", "   ", "\n\t", 123, None, ["q"], {"q": 1}, "a" * 2001])
async def test_invalid_query_is_rejected(app_factory, query: object) -> None:
    embedder = FakeEmbedder()
    resp = await call(app_factory(embedder), {"query": query, "kbIds": [1]})
    assert resp.status_code == 422
    assert embedder.calls == []


async def test_query_length_limit_applies_after_trimming(app_factory) -> None:
    ok = await call(app_factory(), {"query": "  " + "a" * 2000 + "  ", "kbIds": [1]})
    assert ok.status_code == 200


async def test_missing_query_is_rejected(app_factory) -> None:
    assert (await call(app_factory(), {"kbIds": [1]})).status_code == 422


async def test_unknown_fields_are_rejected(app_factory) -> None:
    resp = await call(app_factory(), {"query": "q", "kbIds": [1], "kbid": [2]})
    assert resp.status_code == 422


@pytest.mark.parametrize("raw", [b"", b"not json", b"[1, 2]", b'"str"', b"null", b'{"query": '])
async def test_malformed_bodies_are_rejected(app_factory, raw: bytes) -> None:
    resp = await call(app_factory(), raw=raw)
    assert resp.status_code == 422


# ------------------------------------------------------------------ 错误响应不回显输入

LEAK_MARKERS = ["绝密查询ZX9Q", "SECRET-KB-VALUE-ZX9Q", "secret_key_ZX9Q"]


@pytest.mark.parametrize(
    "body",
    [
        {"query": "", "kbIds": ["SECRET-KB-VALUE-ZX9Q"]},
        {"query": "绝密查询ZX9Q" * 400, "kbIds": [1]},
        {"query": "绝密查询ZX9Q", "kbIds": [1], "topK": "SECRET-KB-VALUE-ZX9Q"},
        {"query": "绝密查询ZX9Q", "kbIds": [1], "secret_key_ZX9Q": "SECRET-KB-VALUE-ZX9Q"},
        {"query": "绝密查询ZX9Q", "kbIds": [{"SECRET-KB-VALUE-ZX9Q": 1}]},
    ],
)
async def test_validation_errors_do_not_echo_the_request_values(app_factory, body: dict) -> None:
    resp = await call(app_factory(), body)
    assert resp.status_code == 422
    for marker in LEAK_MARKERS:
        assert marker not in resp.text
    assert "input" not in resp.json().get("errors", [{}])[0]


async def test_invalid_json_body_is_not_echoed(app_factory) -> None:
    resp = await call(app_factory(), raw='{"query": "绝密查询ZX9Q", '.encode())
    assert resp.status_code == 422
    assert "绝密查询ZX9Q" not in resp.text


async def test_validation_error_response_names_the_field_and_reason(app_factory) -> None:
    resp = await call(app_factory(), {"query": "q", "kbIds": [1], "topK": 99})
    body = resp.json()
    assert body["detail"] == "invalid request"
    (error,) = body["errors"]
    assert error["loc"] == ["body", "topK"]
    assert error["msg"]
    assert set(error) == {"loc", "msg", "type"}  # 不含 input、ctx


# ------------------------------------------------------------------ 失败映射


async def test_embedding_failure_maps_to_502_with_a_fixed_message(
    app_factory, pool: AsyncConnectionPool
) -> None:
    s = await seed(pool, doc_status="READY")
    embedder = FakeEmbedder(fail_times=1, error=EmbeddingError("内部细节：HTTP 500 绝密查询ZX9Q"))
    resp = await call(app_factory(embedder), {"query": "q", "kbIds": [s.kb_id]})
    assert resp.status_code == 502
    assert resp.json() == {"detail": "embedding service failed"}
    assert "绝密" not in resp.text


@pytest.mark.parametrize(
    "error",
    [
        psycopg.OperationalError("connection refused"),
        psycopg.errors.QueryCanceled("canceling statement due to statement timeout"),
    ],
    ids=["unavailable", "statement-timeout"],
)
async def test_database_failure_maps_to_503(
    settings: Settings, pool: AsyncConnectionPool, monkeypatch: pytest.MonkeyPatch, error: Exception
) -> None:
    async def boom(self, *args, **kwargs):
        raise error

    monkeypatch.setattr(VectorSearch, "search", boom)
    resp = await call(build_app(settings, pool), {"query": "q", "kbIds": [1]})
    assert resp.status_code == 503
    assert resp.json() == {"detail": "database unavailable"}


async def test_database_failure_with_an_exhausted_pool_maps_to_503(settings: Settings) -> None:
    from psycopg_pool import PoolTimeout

    class TimeoutPool:
        def connection(self):
            raise PoolTimeout("couldn't get a connection after 30.00 sec")

    service = RetrievalService(FakeEmbedder(), VectorSearch(TimeoutPool()))  # type: ignore[arg-type]
    app = create_app(settings, resources=Resources(retrieval=service))
    assert (await call(app, {"query": "q", "kbIds": [1]})).status_code == 503


async def test_unexpected_errors_stay_500_and_do_not_leak(
    settings: Settings, pool: AsyncConnectionPool, monkeypatch: pytest.MonkeyPatch
) -> None:
    async def boom(self, *args, **kwargs):
        raise RuntimeError("内部细节 绝密查询ZX9Q")

    monkeypatch.setattr(VectorSearch, "search", boom)
    resp = await call(build_app(settings, pool), {"query": "q", "kbIds": [1]})
    assert resp.status_code == 500
    assert "绝密" not in resp.text


async def test_not_ready_service_returns_503_but_health_still_works(settings: Settings) -> None:
    app = create_app(settings)  # 没有注入资源，也没有运行 lifespan：等同于尚未初始化完成
    resp = await call(app, {"query": "q", "kbIds": [1]})
    assert resp.status_code == 503
    assert resp.json() == {"detail": "service not ready"}

    transport = httpx.ASGITransport(app=app)
    async with httpx.AsyncClient(transport=transport, base_url="http://test") as client:
        health = await client.get("/internal/health", headers=AUTH)
    assert health.status_code == 200


# ------------------------------------------------------------------ 日志


async def test_query_text_does_not_appear_in_any_log_output(
    app_factory, pool: AsyncConnectionPool, capsys: pytest.CaptureFixture[str]
) -> None:
    """create_app 会重新配置根日志（JSON 输出到 stdout），所以这里捕获 stdout 而不是 caplog。"""
    s = await seed(pool, doc_status="READY")
    marker = "绝密查询ZX9Q"
    capsys.readouterr()

    await call(app_factory(), {"query": marker, "kbIds": [s.kb_id]})
    await call(app_factory(), {"query": marker, "kbIds": ["bad"]})  # 422
    await call(
        app_factory(FakeEmbedder(fail_times=1)), {"query": marker, "kbIds": [s.kb_id]}
    )  # 502

    out = capsys.readouterr().out
    assert marker not in out
    assert out.count("/internal/retrieve") == 3  # 三次访问都有日志，只是没有请求体
    assert "检索完成" in out
