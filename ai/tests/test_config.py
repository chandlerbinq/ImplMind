import pytest
from pydantic import ValidationError

from app.core.config import Settings, get_settings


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


@pytest.mark.parametrize("placeholder", ["change_me", "CHANGE_ME", "changeme", "", "   "])
def test_placeholder_token_is_rejected(placeholder: str) -> None:
    with pytest.raises(ValidationError):
        make(internal_token=placeholder)


def test_short_token_is_rejected_and_not_echoed_in_error() -> None:
    short = "short-secret-xyz"  # 16 个字符以下
    assert len(short) < 20
    with pytest.raises(ValidationError) as exc_info:
        make(internal_token="s3cret-9z")
    assert "s3cret-9z" not in str(exc_info.value)
    assert short not in str(exc_info.value)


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
