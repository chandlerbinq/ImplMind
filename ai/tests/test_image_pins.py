"""镜像版本固定：compose、Python 测试、Java 测试必须使用同一个、带明确版本号的 pgvector 镜像。

背景：`pgvector/pgvector:pg18` 是浮动标签。2026-12 镜像更新到 pgvector 1.0.0，`hnsw.iterative_scan`
的默认值随之改变，CI 因此变红，而开发库仍是 0.8.7。三处各写一份、没有校验时，这类漂移很难发现。
升级 pgvector 是一次有意的操作：同时改下面三处，并对已有的库执行 `ALTER EXTENSION vector UPDATE`。
"""

import re
from pathlib import Path

from tests.conftest import PG_IMAGE

ROOT = Path(__file__).resolve().parents[2]
COMPOSE = ROOT / "deploy" / "docker-compose.yml"
JAVA_CONFIG = (
    ROOT / "server" / "src" / "test" / "java" / "com" / "implmind" / "server"
    / "TestcontainersConfiguration.java"
)  # fmt: skip
EXPLICIT_VERSION = re.compile(r"pgvector/pgvector:\d+\.\d+\.\d+-pg\d+")


def compose_image() -> str:
    match = re.search(r"^\s*image:\s*(pgvector/pgvector:\S+)\s*$", COMPOSE.read_text("utf-8"), re.M)
    assert match, "deploy/docker-compose.yml 里找不到 pgvector 镜像"
    return match.group(1)


def java_image() -> str:
    match = re.search(r'"(pgvector/pgvector:[^"]+)"', JAVA_CONFIG.read_text("utf-8"))
    assert match, "TestcontainersConfiguration.java 里找不到 pgvector 镜像"
    return match.group(1)


def test_all_three_places_use_the_same_image() -> None:
    assert compose_image() == PG_IMAGE == java_image()


def test_the_image_tag_pins_an_explicit_pgvector_version() -> None:
    for image in (compose_image(), PG_IMAGE, java_image()):
        assert EXPLICIT_VERSION.fullmatch(image), f"镜像标签必须带明确的 pgvector 版本：{image}"


def test_the_architecture_document_names_the_same_image() -> None:
    assert f"`{PG_IMAGE}`" in (ROOT / "docs" / "ARCHITECTURE.md").read_text("utf-8")
