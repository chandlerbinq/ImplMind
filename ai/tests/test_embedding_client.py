"""Embedding 客户端：用 MockTransport 模拟接口，不访问网络。"""

import json

import httpx
import pytest

from app.core.config import Settings
from app.llm.embedding import EmbeddingClient
from app.llm.errors import EmbeddingError

DIM = 1024


def vec(seed: int, dim: int = DIM) -> list[float]:
    return [float(seed)] + [0.0] * (dim - 1)


def make_client(handler, **kwargs) -> EmbeddingClient:
    return EmbeddingClient(
        base_url="https://emb.test/v1",
        api_key="sk-test-key",
        model="BAAI/bge-m3",
        max_retries=0,
        http_client=httpx.AsyncClient(transport=httpx.MockTransport(handler)),
        **kwargs,
    )


def ok_response(request: httpx.Request, *, shuffle: bool = False, dim: int = DIM) -> httpx.Response:
    texts = json.loads(request.content)["input"]
    # 向量的第一个分量 = 文本里的数字，方便断言顺序
    data = [
        {"object": "embedding", "index": i, "embedding": vec(int(t), dim)}
        for i, t in enumerate(texts)
    ]
    if shuffle:
        data.reverse()
    return httpx.Response(
        200,
        json={
            "object": "list",
            "data": data,
            "model": "m",
            "usage": {"prompt_tokens": 1, "total_tokens": 1},
        },
    )


async def test_returns_vectors_in_input_order() -> None:
    client = make_client(lambda r: ok_response(r))
    result = await client.embed(["3", "1", "2"])
    assert [v[0] for v in result] == [3.0, 1.0, 2.0]


async def test_reorders_when_server_returns_out_of_order() -> None:
    client = make_client(lambda r: ok_response(r, shuffle=True))
    result = await client.embed(["10", "20", "30"])
    assert [v[0] for v in result] == [10.0, 20.0, 30.0]


async def test_splits_into_batches_and_keeps_global_order() -> None:
    seen: list[int] = []

    def handler(request: httpx.Request) -> httpx.Response:
        seen.append(len(json.loads(request.content)["input"]))
        return ok_response(request)

    client = make_client(handler, batch_size=32)
    texts = [str(i) for i in range(70)]
    result = await client.embed(texts)

    assert seen == [32, 32, 6]  # 每批最多 32 条（ARCHITECTURE.md 7.1）
    assert [v[0] for v in result] == [float(i) for i in range(70)]


async def test_empty_input_makes_no_request() -> None:
    def handler(request: httpx.Request) -> httpx.Response:
        raise AssertionError("不应发出请求")

    assert await make_client(handler).embed([]) == []


@pytest.mark.parametrize("bad", ["", "   ", "\n\t"])
async def test_blank_text_is_rejected_before_calling_api(bad: str) -> None:
    def handler(request: httpx.Request) -> httpx.Response:
        raise AssertionError("不应发出请求")

    with pytest.raises(ValueError, match="第 1 条"):
        await make_client(handler).embed(["ok", bad])


async def test_wrong_dimension_is_rejected() -> None:
    client = make_client(lambda r: ok_response(r, dim=768))
    with pytest.raises(EmbeddingError, match="768"):
        await client.embed(["1"])


async def test_missing_vectors_are_rejected() -> None:
    def handler(request: httpx.Request) -> httpx.Response:
        return httpx.Response(
            200,
            json={
                "object": "list",
                "model": "m",
                "data": [{"object": "embedding", "index": 0, "embedding": vec(1)}],
            },
        )

    with pytest.raises(EmbeddingError, match="期望 2"):
        await make_client(handler).embed(["1", "2"])


async def test_sends_model_and_float_encoding() -> None:
    captured = {}

    def handler(request: httpx.Request) -> httpx.Response:
        captured.update(json.loads(request.content))
        captured["auth"] = request.headers["authorization"]
        return ok_response(request)

    await make_client(handler).embed(["1"])
    assert captured["model"] == "BAAI/bge-m3"
    assert captured["encoding_format"] == "float"
    assert captured["auth"] == "Bearer sk-test-key"


@pytest.mark.parametrize("status", [400, 401, 429, 500])
async def test_http_errors_become_embedding_error_without_leaking_content(status: int) -> None:
    secret_doc_text = "客户机密：数据库口令是 hunter2"

    def handler(request: httpx.Request) -> httpx.Response:
        # 部分厂商的错误体会回显请求内容
        return httpx.Response(status, json={"error": {"message": f"bad input: {secret_doc_text}"}})

    with pytest.raises(EmbeddingError) as exc_info:
        await make_client(handler).embed(["1"])
    assert str(status) in str(exc_info.value)
    assert "hunter2" not in str(exc_info.value)
    assert "sk-test-key" not in str(exc_info.value)


async def test_connection_error_becomes_embedding_error() -> None:
    def handler(request: httpx.Request) -> httpx.Response:
        raise httpx.ConnectError("boom")

    with pytest.raises(EmbeddingError, match="APIConnectionError"):
        await make_client(handler).embed(["1"])


async def test_sdk_retries_transient_server_errors() -> None:
    calls = {"n": 0}

    def handler(request: httpx.Request) -> httpx.Response:
        calls["n"] += 1
        if calls["n"] < 3:
            return httpx.Response(503, json={"error": {"message": "busy"}})
        return ok_response(request)

    client = EmbeddingClient(
        base_url="https://emb.test/v1",
        api_key="k",
        model="m",
        max_retries=2,
        http_client=httpx.AsyncClient(transport=httpx.MockTransport(handler)),
    )
    result = await client.embed(["1"])
    assert calls["n"] == 3 and result[0][0] == 1.0


def test_from_settings_requires_api_key() -> None:
    settings = Settings(internal_token="a" * 32, _env_file=None)  # type: ignore[call-arg]
    with pytest.raises(EmbeddingError, match="EMBEDDING_API_KEY"):
        EmbeddingClient.from_settings(settings)


def test_from_settings_uses_configuration() -> None:
    settings = Settings(  # type: ignore[call-arg]
        internal_token="a" * 32, embedding_api_key="sk-x", embedding_batch_size=8, _env_file=None
    )
    assert EmbeddingClient.from_settings(settings)._batch_size == 8


async def test_aclose_releases_the_http_connection() -> None:
    client = make_client(ok_response)
    assert not client._client.is_closed()
    await client.aclose()
    assert client._client.is_closed()
