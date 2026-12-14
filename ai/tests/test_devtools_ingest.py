"""开发用入库命令行：真实的 PostgreSQL 和 Redis，假的向量化。"""

import hashlib
import io
import re
from pathlib import Path

import docx
import pymupdf
import pytest
from pydantic import SecretStr

from app.core.config import Settings
from devtools import ingest_docs
from devtools.ingest_docs import (
    apply_migrations,
    discover_files,
    ensure_database,
    ingest_files,
)
from tests.conftest import PG_DB, PG_PASSWORD, PG_USER, REDIS_TEST_PASSWORD
from tests.db_helpers import fetch_all, fetch_one
from tests.fakes import FakeEmbedder

MD = "# 部署手册\n\n## 3. 安装\n\n先安装依赖，然后启动服务。\n\n## 4. 运维\n\n定期备份。\n".encode()


@pytest.fixture
def settings(pg_settings: Settings, redis_container, tmp_path: Path) -> Settings:
    return pg_settings.model_copy(
        update={
            "redis_host": redis_container.get_container_host_ip(),
            "redis_port": int(redis_container.get_exposed_port(6379)),
            "redis_password": SecretStr(REDIS_TEST_PASSWORD),
            "upload_dir": tmp_path / "uploads",
            "ingest_stream": "implmind:devtools-test",
        }
    )


@pytest.fixture
def docs_dir(tmp_path: Path) -> Path:
    directory = tmp_path / "docs"
    directory.mkdir()
    (directory / "手册.md").write_bytes(MD)
    return directory


def make_noisy_pdf() -> bytes:
    pdf = pymupdf.open()
    for i in range(8):
        page = pdf.new_page()
        page.insert_text((72, 40), "版权所有© 某公司", fontname="china-s", fontsize=9)
        for k in range(4):
            page.insert_text(
                (72, 150 + k * 40),
                f"第{i}页第{k}行：这是正文内容。",
                fontname="china-s",
                fontsize=11,
            )
    return pdf.tobytes()


def make_docx() -> bytes:
    buffer = io.BytesIO()
    document = docx.Document()
    document.add_heading("配置说明", level=1)
    document.add_paragraph("先修改配置文件，再重启服务。")
    document.save(buffer)
    return buffer.getvalue()


async def run(settings, directory: Path, kb: str = "测试库", **kw):
    files, _ = discover_files(directory)
    return await ingest_files(settings, files, kb, embedder=FakeEmbedder(), **kw)


# ------------------------------------------------------------------ 文件发现


def test_discover_files_separates_supported_from_ignored(tmp_path: Path) -> None:
    for name in ["a.md", "b.PDF", "c.docx", "d.docs", "e.txt", "noext", ".hidden.md"]:
        (tmp_path / name).write_bytes(b"x")
    (tmp_path / "sub").mkdir()
    supported, ignored = discover_files(tmp_path)
    assert [p.name for p in supported] == ["a.md", "b.PDF", "c.docx"]
    assert [p.name for p in ignored] == ["d.docs", "e.txt", "noext"]  # 子目录和隐藏文件不算


# ------------------------------------------------------------------ 入库


async def test_files_are_registered_and_processed_like_a_java_upload(
    settings: Settings, docs_dir: Path
) -> None:
    (docs_dir / "说明.docx").write_bytes(make_docx())
    results = await run(settings, docs_dir)

    assert {(r.file_name, r.status) for r in results} == {
        ("手册.md", "READY"),
        ("说明.docx", "READY"),
    }
    assert all(r.chunk_count > 0 and r.error is None for r in results)

    from app.core.db import create_pool

    pool = await create_pool(settings, min_size=1, max_size=2)
    try:
        rows = await fetch_all(
            pool,
            "SELECT file_name, file_type, file_size, file_hash, storage_path, status, chunk_count "
            "FROM document ORDER BY file_name",
        )
        for _name, _type, size, digest, storage_path, status, count in rows:
            assert status == "READY" and count > 0
            # 与 Java 一致：相对路径 {kbId}/{uuid}.{ext}，不使用原始文件名
            assert re.fullmatch(r"\d+/[0-9a-f-]{36}\.(md|docx)", storage_path), storage_path
            stored = (settings.upload_dir / storage_path).read_bytes()
            assert hashlib.sha256(stored).hexdigest() == digest and len(stored) == size
        assert (await fetch_one(pool, "SELECT count(*) FROM chunk"))[0] == sum(r[6] for r in rows)
        tasks = await fetch_all(
            pool, "SELECT action, status, published_at IS NOT NULL FROM ingest_task"
        )
        assert tasks == [("index", "SUCCEEDED", True)] * 2
    finally:
        await pool.close()


async def test_running_twice_does_not_duplicate_documents(
    settings: Settings, docs_dir: Path
) -> None:
    first = await run(settings, docs_dir)
    second = await run(settings, docs_dir)

    assert first[0].status == "READY"
    assert second[0].status == "已存在"
    assert second[0].chunk_count == first[0].chunk_count

    from app.core.db import create_pool

    pool = await create_pool(settings, min_size=1, max_size=2)
    try:
        assert (await fetch_one(pool, "SELECT count(*) FROM document"))[0] == 1
        assert (await fetch_one(pool, "SELECT count(*) FROM ingest_task"))[0] == 1
        assert len(list((settings.upload_dir / "1").iterdir())) == 1  # 没有重复拷贝文件
    finally:
        await pool.close()


async def test_a_deleted_document_does_not_block_uploading_the_same_file_again(
    settings: Settings, docs_dir: Path
) -> None:
    """与 Java 一致：(kb_id, file_hash) 的唯一约束只对未删除的文档生效，软删除后可以重新上传。"""
    from app.core.db import create_pool

    await run(settings, docs_dir)
    pool = await create_pool(settings, min_size=1, max_size=2)
    try:
        async with pool.connection() as conn:
            await conn.execute("UPDATE document SET deleted = true")
        results = await run(settings, docs_dir)
        assert results[0].status == "READY"
        assert (await fetch_one(pool, "SELECT count(*) FROM document"))[0] == 2
    finally:
        await pool.close()


async def test_the_same_files_can_go_into_two_knowledge_bases(
    settings: Settings, docs_dir: Path
) -> None:
    await run(settings, docs_dir, "库甲")
    results = await run(settings, docs_dir, "库乙")
    assert results[0].status == "READY"

    from app.core.db import create_pool

    pool = await create_pool(settings, min_size=1, max_size=2)
    try:
        rows = await fetch_all(pool, "SELECT name FROM knowledge_base ORDER BY id")
        assert rows == [("库甲",), ("库乙",)]
        per_kb = await fetch_all(
            pool, "SELECT kb_id, count(*) FROM chunk GROUP BY kb_id ORDER BY kb_id"
        )
        assert len(per_kb) == 2 and per_kb[0][1] == per_kb[1][1]
    finally:
        await pool.close()


async def test_a_broken_file_is_reported_as_failed_with_a_reason(
    settings: Settings, docs_dir: Path
) -> None:
    (docs_dir / "坏文件.pdf").write_bytes(b"%PDF-1.4 this is not really a pdf")
    results = {r.file_name: r for r in await run(settings, docs_dir)}

    assert results["手册.md"].status == "READY"  # 一个文件失败不影响其它文件
    assert results["坏文件.pdf"].status == "FAILED"
    assert results["坏文件.pdf"].error


async def test_the_noise_switch_reaches_the_worker(settings: Settings, tmp_path: Path) -> None:
    directory = tmp_path / "pdfs"
    directory.mkdir()
    (directory / "手册.pdf").write_bytes(make_noisy_pdf())

    cleaned = await run(settings.model_copy(update={"ingest_clean_noise": True}), directory, "清洗")
    raw = await run(settings.model_copy(update={"ingest_clean_noise": False}), directory, "原样")
    assert cleaned[0].status == raw[0].status == "READY"

    from app.core.db import create_pool

    pool = await create_pool(settings, min_size=1, max_size=2)
    try:

        async def joined(kb: str) -> str:
            rows = await fetch_all(
                pool,
                "SELECT c.content FROM chunk c JOIN knowledge_base k ON k.id = c.kb_id "
                "WHERE k.name = %s",
                (kb,),
            )
            return "\n".join(r[0] for r in rows)

        assert "版权所有" not in await joined("清洗")
        assert "版权所有" in await joined("原样")
    finally:
        await pool.close()


async def test_unsupported_files_are_never_registered(settings: Settings, docs_dir: Path) -> None:
    (docs_dir / "笔记.txt").write_bytes(b"x")
    files, ignored = discover_files(docs_dir)
    assert [p.name for p in ignored] == ["笔记.txt"]
    await ingest_files(settings, files, "测试库", embedder=FakeEmbedder())

    from app.core.db import create_pool

    pool = await create_pool(settings, min_size=1, max_size=2)
    try:
        assert [r[0] for r in await fetch_all(pool, "SELECT file_name FROM document")] == [
            "手册.md"
        ]
    finally:
        await pool.close()


async def test_timeout_is_reported_when_nothing_consumes_the_task(
    settings: Settings, docs_dir: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    async def never(self):
        await __import__("asyncio").sleep(0.05)
        return 0

    monkeypatch.setattr(ingest_docs.IngestWorker, "run_once", never)
    with pytest.raises(TimeoutError):
        await run(settings, docs_dir, timeout=0.3)


# ------------------------------------------------------------------ 账号


async def test_the_tool_uses_the_owner_account_even_when_the_service_account_is_restricted(
    restricted_settings: Settings, pg_container, tmp_path: Path, redis_container, docs_dir: Path
) -> None:
    """生产配置的形状：服务账号是受限角色，属主账号另有一份。工具要建库、执行迁移、登记用户、
    知识库和文档，这些受限角色都做不了——能跑通，就说明三处连接用的都是属主账号。"""
    import psycopg

    name = "devtools_owner_scratch"
    admin = psycopg.connect(pg_container.conninfo, autocommit=True)
    admin.execute(f"DROP DATABASE IF EXISTS {name} WITH (FORCE)")
    try:
        target = restricted_settings.model_copy(
            update={
                "postgres_db": name,
                "redis_host": redis_container.get_container_host_ip(),
                "redis_port": int(redis_container.get_exposed_port(6379)),
                "redis_password": SecretStr(REDIS_TEST_PASSWORD),
                "upload_dir": tmp_path / "uploads",
                "ingest_stream": "implmind:devtools-owner-test",
            }
        )
        results = await run(target, docs_dir, create_database=True)
        assert [(r.file_name, r.status) for r in results] == [("手册.md", "READY")]
    finally:
        admin.execute(f"DROP DATABASE IF EXISTS {name} WITH (FORCE)")
        admin.close()


# ------------------------------------------------------------------ 建库与迁移


async def test_ensure_database_and_migrations_are_idempotent(
    pg_settings: Settings, pg_container
) -> None:
    name = "devtools_scratch"
    import psycopg

    admin = psycopg.connect(pg_container.conninfo, autocommit=True)
    admin.execute(f"DROP DATABASE IF EXISTS {name} WITH (FORCE)")
    try:
        target = pg_settings.model_copy(update={"postgres_db": name})
        assert await ensure_database(target, name) is True
        assert await ensure_database(target, name) is False

        from app.core.db import build_conninfo

        assert apply_migrations(build_conninfo(target)) is True
        assert apply_migrations(build_conninfo(target)) is False  # 已经有表结构：不重复执行
        with psycopg.connect(build_conninfo(target)) as conn:
            tables = {
                r[0]
                for r in conn.execute(
                    "SELECT table_name FROM information_schema.tables WHERE table_schema = 'public'"
                )
            }
        assert {"knowledge_base", "document", "chunk", "ingest_task"} <= tables
    finally:
        admin.execute(f"DROP DATABASE IF EXISTS {name} WITH (FORCE)")
        admin.close()


@pytest.mark.parametrize(
    "bad", ["Bad-Name", "a b", "x; DROP DATABASE y", "1abc", "", "a" * 64, "ABC"]
)
async def test_database_names_are_validated_before_use(pg_settings: Settings, bad: str) -> None:
    with pytest.raises(ValueError, match="数据库名"):
        await ensure_database(pg_settings, bad)


# ------------------------------------------------------------------ 命令行参数


def test_arguments_override_settings(pg_settings: Settings, tmp_path: Path) -> None:
    args = ingest_docs.build_parser().parse_args(
        ["--files", str(tmp_path), "--kb", "k", "--database", "other_db", "--stream", "s1",
         "--upload-dir", str(tmp_path / "u"), "--no-clean-noise"]
    )  # fmt: skip
    result = ingest_docs.settings_from_args(args, pg_settings)
    assert (result.postgres_db, result.ingest_stream, result.upload_dir) == (
        "other_db",
        "s1",
        tmp_path / "u",
    )
    assert result.ingest_clean_noise is False
    assert pg_settings.postgres_db == PG_DB  # 原对象不被修改


def test_arguments_default_to_the_configuration(pg_settings: Settings, tmp_path: Path) -> None:
    args = ingest_docs.build_parser().parse_args(["--files", str(tmp_path), "--kb", "k"])
    result = ingest_docs.settings_from_args(args, pg_settings)
    assert result.postgres_db == pg_settings.postgres_db
    assert result.ingest_clean_noise is True
    assert PG_USER and PG_PASSWORD


def test_the_default_stream_is_separate_from_the_production_one(
    pg_settings: Settings, tmp_path: Path
) -> None:
    """共用 Stream 时，工具会读走真实任务的消息，生产 Worker 也会读走工具的消息。"""
    args = ingest_docs.build_parser().parse_args(["--files", str(tmp_path), "--kb", "k"])
    result = ingest_docs.settings_from_args(args, pg_settings)
    assert result.ingest_stream == f"{pg_settings.ingest_stream}:devtools"
    assert result.ingest_stream != pg_settings.ingest_stream
    assert result.ingest_consumer_group == pg_settings.ingest_consumer_group


def test_main_refuses_to_run_without_an_explicit_database(
    monkeypatch: pytest.MonkeyPatch, docs_dir: Path, capsys, pg_settings
) -> None:
    async def must_not_run(*args, **kwargs):
        raise AssertionError("不应该开始入库")

    monkeypatch.setattr(ingest_docs, "ingest_files", must_not_run)
    monkeypatch.setattr(ingest_docs, "get_settings", lambda: pg_settings)
    assert ingest_docs.main(["--files", str(docs_dir), "--kb", "库"]) == 2
    assert "必须指定 --database" in capsys.readouterr().err


def test_main_rejects_missing_directory_and_empty_directory(tmp_path: Path, capsys) -> None:
    db = ["--database", "eval_db"]
    assert ingest_docs.main(["--files", str(tmp_path / "nope"), "--kb", "k", *db]) == 2
    (tmp_path / "only.txt").write_bytes(b"x")
    assert ingest_docs.main(["--files", str(tmp_path), "--kb", "k", *db]) == 2
    err = capsys.readouterr().err
    assert "不存在" in err and "忽略" in err and "没有可入库的文件" in err


async def test_a_deleted_knowledge_base_is_not_reused(settings: Settings, docs_dir: Path) -> None:
    from app.core.db import create_pool

    await run(settings, docs_dir, "同名库")
    pool = await create_pool(settings, min_size=1, max_size=2)
    try:
        async with pool.connection() as conn:
            await conn.execute("UPDATE knowledge_base SET deleted = true")
        await run(settings, docs_dir, "同名库")
        rows = await fetch_all(pool, "SELECT name, deleted FROM knowledge_base ORDER BY id")
        assert rows == [("同名库", True), ("同名库", False)]
    finally:
        await pool.close()


async def test_an_old_error_message_is_not_shown_for_a_document_that_is_ready(
    settings: Settings, docs_dir: Path
) -> None:
    from app.core.db import create_pool

    await run(settings, docs_dir)
    pool = await create_pool(settings, min_size=1, max_size=2)
    try:
        async with pool.connection() as conn:
            await conn.execute("UPDATE ingest_task SET error_msg = '第一次尝试时的旧错误'")
        results = await run(settings, docs_dir)  # 第二次：已存在，只读取状态
        assert results[0].status == "已存在" and results[0].error is None
    finally:
        await pool.close()


def test_migrations_run_in_numeric_version_order(
    pg_container, pg_settings: Settings, tmp_path: Path
) -> None:
    """V10 必须排在 V2 之后（按字符串排序会反过来）。"""
    import psycopg

    from app.core.db import build_conninfo

    (tmp_path / "V1__a.sql").write_text(
        "CREATE TABLE knowledge_base (id int); CREATE TABLE trail (step text);", encoding="utf-8"
    )
    (tmp_path / "V2__b.sql").write_text("INSERT INTO trail VALUES ('V2');", encoding="utf-8")
    (tmp_path / "V10__c.sql").write_text("INSERT INTO trail VALUES ('V10');", encoding="utf-8")
    name = "devtools_order"
    admin = psycopg.connect(pg_container.conninfo, autocommit=True)
    admin.execute(f"DROP DATABASE IF EXISTS {name} WITH (FORCE)")
    admin.execute(f"CREATE DATABASE {name}")
    try:
        conninfo = build_conninfo(pg_settings.model_copy(update={"postgres_db": name}))
        assert apply_migrations(conninfo, tmp_path) is True
        with psycopg.connect(conninfo) as conn:
            assert conn.execute("SELECT step FROM trail").fetchall() == [("V2",), ("V10",)]
    finally:
        admin.execute(f"DROP DATABASE IF EXISTS {name} WITH (FORCE)")
        admin.close()


def test_main_exit_code_and_output(
    monkeypatch: pytest.MonkeyPatch, docs_dir: Path, capsys, pg_settings
) -> None:
    from devtools.ingest_docs import Result

    def run_main(results: list[Result]) -> int:
        async def fake_ingest(settings, files, kb, **kwargs):
            return results

        monkeypatch.setattr(ingest_docs, "ingest_files", fake_ingest)
        monkeypatch.setattr(ingest_docs, "get_settings", lambda: pg_settings)
        return ingest_docs.main(
            [
                "--files",
                str(docs_dir),
                "--kb",
                "库",
                "--database",
                "eval_db",
                "--upload-dir",
                str(docs_dir / "u"),
            ]  # fmt: skip
        )

    assert run_main([Result("a.md", "READY", 3), Result("b.md", "已存在", 2)]) == 0
    out = capsys.readouterr().out
    assert "a.md: READY，3 个切片" in out and "b.md: 已存在，2 个切片" in out
    assert "知识库 库" in out and "PDF 噪声清洗 开" in out

    assert (
        run_main([Result("a.md", "READY", 3), Result("c.pdf", "FAILED", 0, "PDF 文件无法打开")])
        == 1
    )
    assert "c.pdf: FAILED，0 个切片，原因：PDF 文件无法打开" in capsys.readouterr().out
