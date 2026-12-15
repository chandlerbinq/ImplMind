"""配置加载。变量名与仓库根目录 .env.example 保持一致；真实环境变量优先于 .env 文件。"""

import os
from functools import lru_cache
from pathlib import Path

from pydantic import SecretStr, field_validator, model_validator
from pydantic_settings import BaseSettings, SettingsConfigDict

# ai/app/core/config.py -> 仓库根目录。容器内没有这个文件，缺失时会被忽略，只读环境变量。
_ROOT_ENV = Path(__file__).resolve().parents[3] / ".env"

# 示例值 change_me 只有 9 个字符，会被长度检查拒绝，所以不需要单独维护一份"示例值黑名单"
MIN_TOKEN_LENGTH = 16

# chunk.embedding 的列类型是 vector(1024)（见 V1__init.sql），维度改动需要新的 Flyway 脚本并重建索引
EMBEDDING_DIM = 1024

# 检索参数的上限。MAX_TOP_K 同时是接口 topK 的上限（见 api/retrieve.py）；
# MAX_EF_SEARCH 是 pgvector 对 hnsw.ef_search 的硬上限
MAX_TOP_K = 50
MAX_EF_SEARCH = 1000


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

    # ---- 以下各项的变量名与默认值以 .env.example 为准 ----
    # 密钥和模型名没有默认值，且设为可选：只有真正用到它们的组件（数据库连接池、模型客户端）
    # 在构造时检查并报出清晰的错误，这样不涉及它们的代码和测试不必配置整套环境。

    # PostgreSQL
    postgres_host: str = "localhost"
    postgres_port: int = 5432
    postgres_db: str = "implmind"
    # 服务进程（API 和 Worker）用受限的角色 implmind_ai 连接，只有它需要的权限
    # （docs/adr/0014-python-database-role.md）。角色由 Java 侧的 Flyway 创建，
    # 口令由 Java 启动时同步。
    ai_db_user: str = "implmind_ai"
    ai_db_password: SecretStr | None = None
    # 属主账号：服务进程不使用，生产环境里不要给 ai 容器。只有 devtools/ingest_docs.py 用它
    # （建库、执行迁移、登记用户和知识库），那是只在开发机上运行的工具。
    postgres_user: str = "implmind"
    postgres_password: SecretStr | None = None

    # Redis
    redis_host: str = "localhost"
    redis_port: int = 6379
    redis_password: SecretStr | None = None

    # 大模型（OpenAI 兼容接口）
    llm_base_url: str = "https://api.deepseek.com"
    llm_api_key: SecretStr | None = None
    llm_model: str | None = None
    llm_timeout_seconds: float = 60  # 总超时：超过即判定失败
    llm_first_token_timeout_seconds: float = 15  # 首 token 超时：超过即判定失败
    # 推理模型默认会先"思考"，首 token 更慢且思考内容也计费。问答默认关闭，M4 评测时再对比。
    # 关闭时会向接口发送 DeepSeek 的 thinking 参数；换用不支持该参数的厂商时需要处理。
    llm_thinking_enabled: bool = False

    # Embedding（维度固定 1024，换模型需重建索引）
    embedding_base_url: str = "https://api.siliconflow.cn/v1"
    embedding_api_key: SecretStr | None = None
    embedding_model: str = "BAAI/bge-m3"
    embedding_dim: int = EMBEDDING_DIM
    embedding_batch_size: int = 32

    # 切分与检索。chunk_size 约束的是正文长度，不含拼接在开头的标题路径（见 ingest/chunker.py）
    chunk_size: int = 600
    chunk_overlap: int = 100

    # 入库 Worker（ARCHITECTURE.md 5.6）
    ingest_stream: str = "implmind:ingest"
    ingest_consumer_group: str = "ai-workers"
    ingest_max_attempts: int = 3  # 含首次处理
    # Java 写入、Python 只读的共享卷。document.storage_path 是相对于它的路径
    upload_dir: Path = Path("/data/appdata/implmind/uploads")
    upload_max_size_mb: int = 50
    # PDF 噪声清洗（页眉页脚、目录、封面、声明等），见 docs/adr/0007-pdf-noise-cleaning.md
    ingest_clean_noise: bool = True

    # 向量检索（ARCHITECTURE.md 第 6 节）
    retrieve_top_k: int = 5  # /internal/retrieve 未指定 topK 时的默认值
    hnsw_ef_search: int = 100  # HNSW 查询时的候选队列长度：越大召回越高、越慢
    # 问答时只有余弦相似度不低于该值的切片进入提示词；一个都没有就不调用大模型。
    # 0.45 由 M1 评测校准（docs/adr/0008-eval-method.md）：高于完全无关问题的得分（约 0.39），
    # 低于所有含证据片段的得分（最低 0.512）。同领域但没有答案的问题得分与有答案的重叠，不靠它挡
    relevance_threshold: float = 0.45

    @field_validator("relevance_threshold")
    @classmethod
    def _threshold_in_range(cls, value: float) -> float:
        # 不接受 nan（比较永远为假）和范围之外的值。0 表示几乎不过滤，1 表示只接受完全相同的向量
        if not 0 <= value <= 1:
            raise ValueError("RELEVANCE_THRESHOLD 必须在 0 到 1 之间")
        return value

    @field_validator("retrieve_top_k")
    @classmethod
    def _top_k_in_range(cls, value: int) -> int:
        if not 1 <= value <= MAX_TOP_K:
            raise ValueError(f"RETRIEVE_TOP_K 必须在 1 到 {MAX_TOP_K} 之间")
        return value

    @field_validator("hnsw_ef_search")
    @classmethod
    def _ef_search_in_range(cls, value: int) -> int:
        # pgvector 允许 1–1000；越界值会被 set_config 接受但在查询时才失败，所以启动时就拒绝
        if not 1 <= value <= MAX_EF_SEARCH:
            raise ValueError(f"HNSW_EF_SEARCH 必须在 1 到 {MAX_EF_SEARCH} 之间")
        return value

    @field_validator("embedding_dim")
    @classmethod
    def _dim_matches_column(cls, value: int) -> int:
        if value != EMBEDDING_DIM:
            raise ValueError(
                f"EMBEDDING_DIM 必须是 {EMBEDDING_DIM}：数据库列是 vector({EMBEDDING_DIM})，"
                "换维度需要先写 Flyway 脚本并重建索引（见 ARCHITECTURE.md 第 3 节）"
            )
        return value

    @field_validator("ingest_max_attempts", "upload_max_size_mb")
    @classmethod
    def _at_least_one(cls, value: int) -> int:
        if value < 1:
            raise ValueError("INGEST_MAX_ATTEMPTS 与 UPLOAD_MAX_SIZE_MB 必须 >= 1")
        return value

    @field_validator("embedding_batch_size")
    @classmethod
    def _batch_size_positive(cls, value: int) -> int:
        if value < 1:
            raise ValueError("EMBEDDING_BATCH_SIZE 必须 >= 1")
        return value

    @model_validator(mode="after")
    def _chunking_is_consistent(self) -> "Settings":
        # 与 chunker 的校验一致，让错误配置在服务启动时就失败，而不是等到第一份文档入库
        if self.chunk_size < 50:
            raise ValueError("CHUNK_SIZE 过小（至少 50）")
        if not 0 <= self.chunk_overlap < self.chunk_size:
            raise ValueError("CHUNK_OVERLAP 必须 >= 0 且小于 CHUNK_SIZE")
        return self

    @field_validator("internal_token")
    @classmethod
    def _token_must_be_real(cls, value: SecretStr) -> SecretStr:
        if len(value.get_secret_value().strip()) < MIN_TOKEN_LENGTH:
            raise ValueError(
                f"INTERNAL_TOKEN 必须是至少 {MIN_TOKEN_LENGTH} 个字符的真实密钥，"
                "不能为空或沿用示例值 change_me。生成：openssl rand -hex 32"
            )
        return value


ENV_FILE_VARIABLE = "IMPLMIND_ENV_FILE"


@lru_cache
def get_settings() -> Settings:
    """读取配置：真实环境变量优先，其次是 .env 文件。

    IMPLMIND_ENV_FILE 可以改变读取哪个文件；设为空串表示不读任何文件，只用环境变量。
    默认读取仓库根目录的 .env。需要这个开关的原因：配置的读取路径固定在类定义里，子进程没法被
    monkeypatch；不提供开关，进程级测试就会读到开发者真实的 .env 并连上真实的数据库和 Redis。
    """
    override = os.environ.get(ENV_FILE_VARIABLE)
    if override is None:
        return Settings()  # type: ignore[call-arg]  # 必填项来自环境变量
    return Settings(_env_file=override or None)  # type: ignore[call-arg]
