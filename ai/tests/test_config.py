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
