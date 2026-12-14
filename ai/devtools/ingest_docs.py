"""开发用入库命令行：在 Java 后端（M2）完成之前，替它把文档送进入库流程。

做的事和 Java 上传接口一样：把文件放进 UPLOAD_DIR、登记 document 和 ingest_task、
向 Redis Stream 投递消息；然后在本进程里跑 Worker，直到任务结束。
写 document、ingest_task 这两张表是 Java 的职责，这里只是开发期的替身，不属于生产代码路径。
因此它用属主账号（POSTGRES_USER / POSTGRES_PASSWORD）连接，而不是服务进程用的受限角色（ADR 0014）。

用法（在 ai/ 目录下）：
    uv run python -m devtools.ingest_docs --files /path/to/docs --kb my-kb
        [--database implmind_eval --create-database] [--no-clean-noise]

输出只有文件名、状态、切片数和错误原因，不打印文档内容。
"""

import argparse
import asyncio
import hashlib
import re
import shutil
import sys
import time
import uuid
from dataclasses import dataclass
from pathlib import Path

import psycopg
from psycopg import sql
from psycopg_pool import AsyncConnectionPool

from app.core.config import Settings, get_settings
from app.core.db import build_conninfo, create_pool
from app.ingest.repository import IngestRepository
from app.ingest.run import build_redis
from app.ingest.worker import IngestWorker
from app.llm.embedding import EmbeddingClient

SUPPORTED_SUFFIXES = {".pdf": "pdf", ".docx": "docx", ".md": "md"}
OWNER_USERNAME = "devtools"
DEV_STREAM_SUFFIX = ":devtools"
DATABASE_NAME = re.compile(r"[a-z][a-z0-9_]{0,62}")
MIGRATION_DIR = (
    Path(__file__).resolve().parents[2]
    / "server"
    / "src"
    / "main"
    / "resources"
    / "db"
    / "migration"
)
TERMINAL_TASK_STATUSES = ("SUCCEEDED", "FAILED")


@dataclass
class Result:
    file_name: str
    status: str  # READY / FAILED / PROCESSING ... 或 "已存在"（同一知识库里已有相同内容的文件）
    chunk_count: int = 0
    error: str | None = None


def discover_files(directory: Path) -> tuple[list[Path], list[Path]]:
    """目录下（不递归）支持的文件，和被忽略的文件。隐藏文件不算。"""
    supported, ignored = [], []
    for path in sorted(directory.iterdir()):
        if path.name.startswith(".") or not path.is_file():
            continue
        (supported if path.suffix.lower() in SUPPORTED_SUFFIXES else ignored).append(path)
    return supported, ignored


# ---------------------------------------------------------------------------
# 数据库
# ---------------------------------------------------------------------------


async def ensure_database(settings: Settings, name: str) -> bool:
    """库不存在就创建，返回是否新建。库名只允许小写字母、数字、下划线（标识符不能参数化）。"""
    if not DATABASE_NAME.fullmatch(name):
        raise ValueError("数据库名只能包含小写字母、数字和下划线，且以字母开头")
    conninfo = build_conninfo(settings.model_copy(update={"postgres_db": "postgres"}), owner=True)
    async with await psycopg.AsyncConnection.connect(conninfo, autocommit=True) as conn:
        exists = await (
            await conn.execute("SELECT 1 FROM pg_database WHERE datname = %s", (name,))
        ).fetchone()
        if exists:
            return False
        await conn.execute(sql.SQL("CREATE DATABASE {}").format(sql.Identifier(name)))
        return True


def apply_migrations(conninfo: str, migration_dir: Path = MIGRATION_DIR) -> bool:
    """库里还没有表结构时，按版本顺序执行 Java 侧的 Flyway 脚本（原样执行，不另写建表语句）。"""

    def version(path: Path) -> int:
        match = re.match(r"V(\d+)__", path.name)
        if not match:
            raise ValueError(f"迁移文件名不符合 V<数字>__ 约定：{path.name}")
        return int(match.group(1))

    with psycopg.connect(conninfo, autocommit=True) as conn:
        if conn.execute("SELECT to_regclass('public.knowledge_base')").fetchone()[0]:
            return False
        for path in sorted(migration_dir.glob("V*.sql"), key=version):
            conn.execute(path.read_text(encoding="utf-8"))
    return True


async def get_or_create_kb(pool: AsyncConnectionPool, name: str) -> int:
    async with pool.connection() as conn:
        found = await (
            await conn.execute(
                "SELECT id FROM knowledge_base WHERE name = %s AND deleted = false", (name,)
            )
        ).fetchone()
        if found:
            return found[0]
        user_id = (
            await (
                await conn.execute(
                    "INSERT INTO sys_user (username, password_hash, display_name) "
                    "VALUES (%s, 'x', %s) "
                    "ON CONFLICT (username) DO UPDATE SET username = EXCLUDED.username "
                    "RETURNING id",
                    (OWNER_USERNAME, OWNER_USERNAME),
                )
            ).fetchone()
        )[0]
        return (
            await (
                await conn.execute(
                    "INSERT INTO knowledge_base (name, created_by) VALUES (%s, %s) RETURNING id",
                    (name, user_id),
                )
            ).fetchone()
        )[0]


# ---------------------------------------------------------------------------
# 登记与投递
# ---------------------------------------------------------------------------


@dataclass
class Registered:
    file_name: str
    task_id: int | None  # None：已存在，没有新建任务
    doc_id: int


def _sha256(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


async def register_files(
    pool: AsyncConnectionPool, redis, settings: Settings, kb_id: int, files: list[Path]
) -> list[Registered]:
    registered: list[Registered] = []
    target_dir = settings.upload_dir / str(kb_id)
    target_dir.mkdir(parents=True, exist_ok=True)

    for path in files:
        data = path.read_bytes()
        digest = _sha256(data)
        file_type = SUPPORTED_SUFFIXES[path.suffix.lower()]
        async with pool.connection() as conn:
            existing = await (
                await conn.execute(
                    "SELECT id FROM document "
                    "WHERE kb_id = %s AND file_hash = %s AND deleted = false",
                    (kb_id, digest),
                )
            ).fetchone()
            if existing:
                registered.append(Registered(path.name, None, existing[0]))
                continue

            # 与 Java 一致：不使用用户的文件名，存成 {kbId}/{uuid}.{ext}，数据库里记相对路径
            storage_path = f"{kb_id}/{uuid.uuid4()}.{file_type}"
            shutil.copyfile(path, settings.upload_dir / storage_path)

            owner = (
                await (
                    await conn.execute(
                        "SELECT created_by FROM knowledge_base WHERE id = %s", (kb_id,)
                    )
                ).fetchone()
            )[0]
            doc_id = (
                await (
                    await conn.execute(
                        "INSERT INTO document (kb_id, file_name, file_type, file_size, file_hash, "
                        "storage_path, status, uploaded_by) "
                        "VALUES (%s, %s, %s, %s, %s, %s, 'PENDING', %s) RETURNING id",
                        (kb_id, path.name, file_type, len(data), digest, storage_path, owner),
                    )
                ).fetchone()
            )[0]
            task_id = (
                await (
                    await conn.execute(
                        "INSERT INTO ingest_task (doc_id, kb_id, action, status) "
                        "VALUES (%s, %s, 'index', 'PENDING') RETURNING id",
                        (doc_id, kb_id),
                    )
                ).fetchone()
            )[0]

        await redis.xadd(
            settings.ingest_stream,
            {
                "taskId": str(task_id),
                "action": "index",
                "docId": str(doc_id),
                "kbId": str(kb_id),
                "filePath": storage_path,
                "fileHash": digest,
            },
        )
        async with pool.connection() as conn:
            await conn.execute(
                "UPDATE ingest_task SET published_at = now() WHERE id = %s", (task_id,)
            )
        registered.append(Registered(path.name, task_id, doc_id))
    return registered


async def _pending_task_ids(pool: AsyncConnectionPool, task_ids: list[int]) -> list[int]:
    async with pool.connection() as conn:
        rows = await (
            await conn.execute(
                "SELECT id FROM ingest_task WHERE id = ANY(%s) AND status <> ALL(%s)",
                (task_ids, list(TERMINAL_TASK_STATUSES)),
            )
        ).fetchall()
    return [r[0] for r in rows]


async def ingest_files(
    settings: Settings,
    files: list[Path],
    kb_name: str,
    *,
    embedder=None,
    timeout: float = 600,
    create_database: bool = False,
) -> list[Result]:
    """登记文件、投递任务、在本进程里跑 Worker 直到全部结束，返回每个文件的结果。"""
    if create_database:
        await ensure_database(settings, settings.postgres_db)
        apply_migrations(build_conninfo(settings, owner=True))

    # 开发工具：要登记用户、知识库和文档，用属主账号（服务进程用受限角色，见 ADR 0014）
    pool = await create_pool(settings, owner=True, min_size=1, max_size=4)
    redis = build_redis(settings)
    own_embedder = embedder is None
    embedder = embedder or EmbeddingClient.from_settings(settings)
    try:
        kb_id = await get_or_create_kb(pool, kb_name)
        registered = await register_files(pool, redis, settings, kb_id, files)
        task_ids = [r.task_id for r in registered if r.task_id is not None]

        if task_ids:
            worker = IngestWorker(
                settings=settings,
                redis=redis,
                repository=IngestRepository(pool),
                embedder=embedder,
                consumer_name="devtools",
            )
            await worker.ensure_group()
            deadline = time.monotonic() + timeout
            while await _pending_task_ids(pool, task_ids):
                if time.monotonic() > deadline:
                    raise TimeoutError(f"{timeout:g} 秒内入库任务没有全部结束")
                await worker.run_once()

        return await _results(pool, registered)
    finally:
        if own_embedder:
            await embedder.aclose()
        await redis.aclose()
        await pool.close()


async def _results(pool: AsyncConnectionPool, registered: list[Registered]) -> list[Result]:
    results = []
    async with pool.connection() as conn:
        for item in registered:
            row = await (
                await conn.execute(
                    "SELECT d.status, d.chunk_count, "
                    "(SELECT t.error_msg FROM ingest_task t WHERE t.doc_id = d.id "
                    " ORDER BY t.id DESC LIMIT 1) FROM document d WHERE d.id = %s",
                    (item.doc_id,),
                )
            ).fetchone()
            status, chunk_count, error = row
            results.append(
                Result(
                    item.file_name,
                    "已存在" if item.task_id is None else status,
                    chunk_count,
                    error if status == "FAILED" else None,
                )
            )
    return results


# ---------------------------------------------------------------------------
# 命令行
# ---------------------------------------------------------------------------


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        description="开发用：把一个目录里的文档送进入库流程（替代 Java 上传，直到 M2 完成）"
    )
    parser.add_argument("--files", type=Path, required=True, help="文档所在目录（不递归）")
    parser.add_argument("--kb", required=True, help="知识库名称，不存在则创建")
    parser.add_argument(
        "--database", help="目标数据库名（必填：工具会写入用户、知识库、文档和任务）"
    )
    parser.add_argument(
        "--create-database", action="store_true", help="数据库不存在时创建，并执行 Flyway 脚本建表"
    )
    parser.add_argument("--upload-dir", type=Path, help="文件存放目录，默认读取配置里的 UPLOAD_DIR")
    parser.add_argument(
        "--stream", help=f"Redis Stream 名称，默认是配置里的 INGEST_STREAM 加 {DEV_STREAM_SUFFIX}"
    )
    parser.add_argument(
        "--no-clean-noise", action="store_true", help="关闭 PDF 噪声清洗（用于对比）"
    )
    parser.add_argument("--timeout", type=float, default=600, help="等待入库完成的秒数")
    return parser


def settings_from_args(args: argparse.Namespace, base: Settings) -> Settings:
    updates: dict = {"ingest_clean_noise": not args.no_clean_noise}
    if args.database:
        updates["postgres_db"] = args.database
    if args.upload_dir:
        updates["upload_dir"] = args.upload_dir
    # 默认用独立的 Stream：和生产 Worker 共用同一个 Stream 和消费组时，两边会读走对方的消息
    updates["ingest_stream"] = args.stream or f"{base.ingest_stream}{DEV_STREAM_SUFFIX}"
    return base.model_copy(update=updates)


def main(argv: list[str] | None = None) -> int:
    args = build_parser().parse_args(argv)
    if not args.files.is_dir():
        print(f"目录不存在：{args.files}", file=sys.stderr)
        return 2
    if not args.database:
        print(
            "必须指定 --database：这个工具会往库里写测试用的用户、知识库、文档和任务，"
            "不应该默认写配置里的业务库。评测用独立的库（如 implmind_eval），"
            "加 --create-database 创建。",
            file=sys.stderr,
        )
        return 2
    files, ignored = discover_files(args.files)
    for path in ignored:
        print(f"忽略（不支持的类型 {path.suffix or '无扩展名'}）：{path.name}", file=sys.stderr)
    if not files:
        print("没有可入库的文件（支持 .pdf .docx .md）", file=sys.stderr)
        return 2

    settings = settings_from_args(args, get_settings())
    settings.upload_dir.mkdir(parents=True, exist_ok=True)
    results = asyncio.run(
        ingest_files(
            settings, files, args.kb, timeout=args.timeout, create_database=args.create_database
        )
    )
    print(
        f"知识库 {args.kb}｜数据库 {settings.postgres_db}｜PDF 噪声清洗 "
        f"{'开' if settings.ingest_clean_noise else '关'}"
    )
    for r in results:
        print(
            f"  {r.file_name}: {r.status}，{r.chunk_count} 个切片"
            + (f"，原因：{r.error}" if r.error else "")
        )
    return 0 if all(r.status in ("READY", "已存在") for r in results) else 1


if __name__ == "__main__":
    sys.exit(main())
