from pathlib import Path

import pytest
from pydantic import ValidationError

from app.core.config import MIN_TOKEN_LENGTH, Settings, get_settings


def make(**kwargs: object) -> Settings:
    return Settings(_env_file=None, **kwargs)  # type: ignore[call-arg]


def test_valid_settings_and_defaults() -> None:
    settings = make(internal_token="a" * 32)
    assert settings.ai_port == 8000
    assert settings.log_level == "INFO"


def test_token_is_required(monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.delenv("INTERNAL_TOKEN", raising=False)
    with pytest.raises(ValidationError):
        make()


@pytest.mark.parametrize("too_short", ["change_me", "CHANGE_ME", "", "   ", "a" * 15])
def test_example_empty_and_short_tokens_are_rejected(too_short: str) -> None:
    with pytest.raises(ValidationError):
        make(internal_token=too_short)


def test_minimum_length_boundary() -> None:
    assert MIN_TOKEN_LENGTH == 16  # 改动最小长度是安全策略变更，需要同步文档
    make(internal_token="a" * MIN_TOKEN_LENGTH)  # 恰好 16 个字符：通过
    with pytest.raises(ValidationError):
        make(internal_token="a" * (MIN_TOKEN_LENGTH - 1))  # 15 个：拒绝


def test_rejected_token_is_not_echoed_in_error() -> None:
    secret = "s3cret-9z-short"  # 15 个字符，必定被拒绝
    assert len(secret) < MIN_TOKEN_LENGTH
    with pytest.raises(ValidationError) as exc_info:
        make(internal_token=secret)
    assert secret not in str(exc_info.value)
    assert secret not in repr(exc_info.value)


def test_values_come_from_environment(monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.setenv("INTERNAL_TOKEN", "e" * 24)
    monkeypatch.setenv("AI_PORT", "9100")
    monkeypatch.setenv("LOG_LEVEL", "DEBUG")
    get_settings.cache_clear()
    try:
        settings = get_settings()
        assert settings.internal_token.get_secret_value() == "e" * 24
        assert settings.ai_port == 9100
        assert settings.log_level == "DEBUG"
    finally:
        get_settings.cache_clear()


def test_token_is_masked_in_repr() -> None:
    settings = make(internal_token="z" * 32)
    assert "z" * 32 not in repr(settings)
    assert "z" * 32 not in str(settings)


def test_new_settings_have_documented_defaults() -> None:
    s = make(internal_token="a" * 32)
    assert (s.embedding_base_url, s.embedding_model) == (
        "https://api.siliconflow.cn/v1",
        "BAAI/bge-m3",
    )
    assert s.embedding_dim == 1024 and s.embedding_batch_size == 32
    assert s.llm_timeout_seconds == 60 and s.llm_first_token_timeout_seconds == 15
    assert s.llm_thinking_enabled is False  # 问答默认关闭思考
    # 密钥没有默认值：没配置就是 None，由用到它的组件报错
    assert s.llm_api_key is None and s.embedding_api_key is None and s.postgres_password is None
    # 服务账号默认是受限角色 implmind_ai，口令没有默认值（ADR 0014）
    assert s.ai_db_user == "implmind_ai" and s.ai_db_password is None


@pytest.mark.parametrize("dim", [512, 768, 1023, 1025, 2048])
def test_embedding_dim_other_than_1024_is_rejected(dim: int) -> None:
    # 数据库列是 vector(1024)，改维度必须先有 Flyway 脚本，不能只改环境变量
    with pytest.raises(ValidationError, match="1024"):
        make(internal_token="a" * 32, embedding_dim=dim)


def test_embedding_batch_size_must_be_positive() -> None:
    with pytest.raises(ValidationError):
        make(internal_token="a" * 32, embedding_batch_size=0)


def test_api_keys_are_masked_in_repr() -> None:
    s = make(
        internal_token="a" * 32,
        llm_api_key="sk-llm-secret-value",
        embedding_api_key="sk-emb-secret-value",
        postgres_password="pg-secret-value",
        ai_db_password="ai-db-secret-value",
    )
    shown = repr(s) + str(s)
    for secret in (
        "sk-llm-secret-value",
        "sk-emb-secret-value",
        "pg-secret-value",
        "ai-db-secret-value",
    ):
        assert secret not in shown


def test_chunking_defaults_match_the_documented_values() -> None:
    s = make(internal_token="a" * 32)
    assert (s.chunk_size, s.chunk_overlap) == (600, 100)  # ARCHITECTURE.md 7.2


@pytest.mark.parametrize(
    ("size", "overlap"), [(600, 600), (600, 601), (600, -1), (49, 0), (100, 100)]
)
def test_inconsistent_chunking_settings_fail_at_startup(size: int, overlap: int) -> None:
    with pytest.raises(ValidationError, match="CHUNK"):
        make(internal_token="a" * 32, chunk_size=size, chunk_overlap=overlap)


def test_chunking_settings_can_be_overridden() -> None:
    s = make(internal_token="a" * 32, chunk_size=800, chunk_overlap=150)
    assert (s.chunk_size, s.chunk_overlap) == (800, 150)


def test_ingest_settings_defaults_match_the_documented_values() -> None:
    s = make(internal_token="a" * 32)
    assert (s.ingest_stream, s.ingest_consumer_group) == ("implmind:ingest", "ai-workers")
    assert s.ingest_max_attempts == 3  # 含首次（5.6）
    assert s.upload_max_size_mb == 50  # 与 Java 侧 UPLOAD_MAX_SIZE_MB 一致


@pytest.mark.parametrize("field", ["ingest_max_attempts", "upload_max_size_mb"])
def test_ingest_limits_must_be_positive(field: str) -> None:
    with pytest.raises(ValidationError):
        make(internal_token="a" * 32, **{field: 0})


def test_env_file_can_be_overridden_or_disabled(tmp_path, monkeypatch) -> None:
    from app.core import config

    custom = tmp_path / "custom.env"
    custom.write_text(
        "INTERNAL_TOKEN=from-custom-file-0123456789\nAI_PORT=9123\n", encoding="utf-8"
    )
    monkeypatch.delenv("INTERNAL_TOKEN", raising=False)
    monkeypatch.delenv("AI_PORT", raising=False)

    monkeypatch.setenv("IMPLMIND_ENV_FILE", str(custom))
    config.get_settings.cache_clear()
    assert config.get_settings().ai_port == 9123  # 读了指定的文件，没有读仓库根目录的 .env

    monkeypatch.setenv("IMPLMIND_ENV_FILE", "")  # 空串：不读任何文件
    config.get_settings.cache_clear()
    with pytest.raises(ValidationError):
        config.get_settings()  # 没有任何来源提供 INTERNAL_TOKEN
    config.get_settings.cache_clear()


def test_retrieval_defaults_match_the_documented_values() -> None:
    settings = make(internal_token="a" * 32)
    assert settings.retrieve_top_k == 5
    assert settings.hnsw_ef_search == 100


@pytest.mark.parametrize(
    ("field", "value"),
    [
        ("retrieve_top_k", 0),
        ("retrieve_top_k", 51),
        ("retrieve_top_k", -1),
        ("hnsw_ef_search", 0),
        ("hnsw_ef_search", 1001),
    ],
)
def test_retrieval_settings_out_of_range_fail_at_startup(field: str, value: int) -> None:
    with pytest.raises(ValidationError):
        make(internal_token="a" * 32, **{field: value})


@pytest.mark.parametrize(
    ("field", "value"), [("retrieve_top_k", 1), ("retrieve_top_k", 50), ("hnsw_ef_search", 1000)]
)
def test_retrieval_settings_boundaries_are_accepted(field: str, value: int) -> None:
    assert getattr(make(internal_token="a" * 32, **{field: value}), field) == value


def test_relevance_threshold_default_matches_env_example() -> None:
    assert make(internal_token="a" * 32).relevance_threshold == 0.45
    example = (Path(__file__).resolve().parents[2] / ".env.example").read_text(encoding="utf-8")
    assert "\nRELEVANCE_THRESHOLD=0.45\n" in example


@pytest.mark.parametrize("value", [-0.01, 1.01, float("nan"), float("inf"), -1])
def test_relevance_threshold_out_of_range_fails_at_startup(value: float) -> None:
    with pytest.raises(ValidationError):
        make(internal_token="a" * 32, relevance_threshold=value)


@pytest.mark.parametrize("value", [0, 0.0, 0.55, 1, 1.0])
def test_relevance_threshold_boundaries_are_accepted(value: float) -> None:
    assert make(internal_token="a" * 32, relevance_threshold=value).relevance_threshold == value


def test_noise_cleaning_is_on_by_default_and_can_be_switched_off(monkeypatch) -> None:
    assert make(internal_token="a" * 32).ingest_clean_noise is True
    assert make(internal_token="a" * 32, ingest_clean_noise=False).ingest_clean_noise is False
    monkeypatch.setenv("INGEST_CLEAN_NOISE", "false")
    assert Settings(internal_token="a" * 32, _env_file=None).ingest_clean_noise is False  # type: ignore[call-arg]
