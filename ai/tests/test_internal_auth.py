"""内部 token 校验：只接受带正确 X-Internal-Token 的请求（ARCHITECTURE.md 第 4、8 节）。"""

import pytest
from fastapi.testclient import TestClient

from tests.conftest import TEST_TOKEN


def test_health_with_correct_token(client: TestClient, auth: dict[str, str]) -> None:
    response = client.get("/internal/health", headers=auth)
    assert response.status_code == 200
    assert response.json() == {"status": "ok"}


def test_health_without_token_is_rejected(client: TestClient) -> None:
    response = client.get("/internal/health")
    assert response.status_code == 401
    assert response.json() == {"detail": "unauthorized"}


@pytest.mark.parametrize(
    "bad_token",
    [
        "",  # 空值
        "wrong",  # 长度不同
        TEST_TOKEN + "x",  # 多一个字符
        TEST_TOKEN[:-1],  # 少一个字符
        TEST_TOKEN.upper(),  # 大小写不同
        f" {TEST_TOKEN}",  # 前导空格
        "Bearer " + TEST_TOKEN,  # 误用 Authorization 的格式
    ],
)
def test_health_with_wrong_token_is_rejected(client: TestClient, bad_token: str) -> None:
    response = client.get("/internal/health", headers={"X-Internal-Token": bad_token})
    assert response.status_code == 401


def test_token_in_wrong_header_or_query_is_not_accepted(client: TestClient) -> None:
    assert client.get("/internal/health", headers={"Authorization": TEST_TOKEN}).status_code == 401
    assert client.get("/internal/health", params={"token": TEST_TOKEN}).status_code == 401
    assert client.get("/internal/health", headers={"X-Token": TEST_TOKEN}).status_code == 401


def test_non_ascii_token_does_not_crash(client: TestClient) -> None:
    response = client.get("/internal/health", headers={"X-Internal-Token": "密钥".encode()})
    assert response.status_code == 401


def test_unauthenticated_requests_cannot_probe_which_paths_exist(client: TestClient) -> None:
    # 不存在的路径、已关闭的文档页：未带 token 时都是 401，而不是 404
    for path in ("/no/such/path", "/docs", "/redoc", "/openapi.json", "/"):
        assert client.get(path).status_code == 401, path


def test_authenticated_unknown_path_is_404(client: TestClient, auth: dict[str, str]) -> None:
    assert client.get("/no/such/path", headers=auth).status_code == 404


def test_api_docs_are_disabled_even_with_token(client: TestClient, auth: dict[str, str]) -> None:
    for path in ("/docs", "/redoc", "/openapi.json"):
        assert client.get(path, headers=auth).status_code == 404, path


def test_other_methods_also_require_token(client: TestClient, auth: dict[str, str]) -> None:
    assert client.post("/internal/health").status_code == 401
    assert client.post("/internal/health", headers=auth).status_code == 405
