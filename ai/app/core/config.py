"""配置加载。变量名与仓库根目录 .env.example 保持一致；真实环境变量优先于 .env 文件。"""

from functools import lru_cache
from pathlib import Path

from pydantic import SecretStr, field_validator
from pydantic_settings import BaseSettings, SettingsConfigDict

# ai/app/core/config.py -> 仓库根目录。容器内没有这个文件，缺失时会被忽略，只读环境变量。
_ROOT_ENV = Path(__file__).resolve().parents[3] / ".env"

_MIN_TOKEN_LENGTH = 16
_PLACEHOLDER_TOKENS = {"change_me", "changeme", ""}


class Settings(BaseSettings):
    model_config = SettingsConfigDict(
        env_file=_ROOT_ENV,
        env_file_encoding="utf-8",
        extra="ignore",  # .env 里还有 Java、Postgres 等其它服务的变量
        hide_input_in_errors=True,  # 校验失败时不把密钥原文打进错误信息
    )

    # Java 调用本服务的共享密钥（INTERNAL_TOKEN），没有默认值：缺失时启动失败
    internal_token: SecretStr
    ai_port: int = 8000
    log_level: str = "INFO"

    @field_validator("internal_token")
    @classmethod
    def _token_must_be_real(cls, value: SecretStr) -> SecretStr:
        token = value.get_secret_value().strip()
        if token.lower() in _PLACEHOLDER_TOKENS or len(token) < _MIN_TOKEN_LENGTH:
            raise ValueError(
                f"INTERNAL_TOKEN 必须是至少 {_MIN_TOKEN_LENGTH} 个字符的真实密钥，"
                "不能为空或沿用示例值。生成：openssl rand -hex 32"
            )
        return value


@lru_cache
def get_settings() -> Settings:
    return Settings()  # type: ignore[call-arg]  # 必填项来自环境变量
