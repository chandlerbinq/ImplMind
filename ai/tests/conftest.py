import pytest
from fastapi.testclient import TestClient

from app.core.config import Settings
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
