import pytest

from app.ingest.tokenizer import to_tsv_tokens


def test_chinese_text_is_segmented_into_words() -> None:
    tokens = to_tsv_tokens("数据库连接失败").split()
    assert "数据库" in tokens and "连接" in tokens and "失败" in tokens


def test_punctuation_and_whitespace_are_dropped() -> None:
    tokens = to_tsv_tokens("检查，配置。\n\t  然后！重启？").split()
    assert not any(t.strip() == "" or not any(c.isalnum() for c in t) for t in tokens)
    assert "检查" in tokens and "重启" in tokens


def test_filenames_and_versions_are_split_into_searchable_parts() -> None:
    # "application.yml" 被拆成 application、yml：用户搜 "yml" 也能命中
    tokens = to_tsv_tokens("修改 application.yml 升级到 v1.5.0").split()
    assert {"application", "yml"} <= set(tokens)
    assert "修改" in tokens


def test_english_and_digits_are_kept() -> None:
    tokens = to_tsv_tokens("PostgreSQL 18 uses port 5432").split()
    assert {"PostgreSQL", "18", "port", "5432"} <= set(tokens)


def test_output_is_single_space_separated_and_has_no_edge_whitespace() -> None:
    out = to_tsv_tokens("  数据库  连接 \n 失败  ")
    assert out == out.strip() and "  " not in out and "\n" not in out


@pytest.mark.parametrize("text", ["", "   ", "，。！？", "\n\n"])
def test_text_without_words_gives_empty_string(text: str) -> None:
    assert to_tsv_tokens(text) == ""


def test_tokenization_is_deterministic() -> None:
    text = "部署手册 3.2 数据库配置：端口 5432"
    assert to_tsv_tokens(text) == to_tsv_tokens(text)


def test_heading_path_words_are_searchable() -> None:
    # chunk 的 content 以标题路径开头，按文档名或章节名做关键词检索应当能命中
    tokens = set(to_tsv_tokens("部署手册 > 3. 安装 > 3.2 数据库配置\n先装依赖").split())
    assert {"部署", "手册", "安装", "数据库", "配置"} <= tokens


def test_tokens_are_safe_to_pass_to_to_tsvector() -> None:
    # 分词结果只含词和单个空格；特殊符号已被丢弃，不会让 tsquery 语法出错
    out = to_tsv_tokens("a & b | !c <-> d:*")
    assert not any(ch in out for ch in "&|!<>:*")


def test_cache_directory_is_configurable(tmp_path) -> None:
    # jieba 是进程级单例：同一进程里词典只初始化一次，之后不会再写缓存。
    # 所以必须在全新的子进程里验证，这也正是容器首次启动时的真实情形。
    import subprocess
    import sys

    target = tmp_path / "jieba-cache"
    result = subprocess.run(
        [
            sys.executable,
            "-c",
            "from app.ingest.tokenizer import to_tsv_tokens; print(to_tsv_tokens('数据库连接'))",
        ],
        env={"JIEBA_CACHE_DIR": str(target), "PATH": "/usr/bin:/bin"},
        capture_output=True,
        text=True,
        timeout=60,
        check=False,
    )
    assert result.returncode == 0, result.stderr
    assert result.stdout.split() == ["数据库", "连接"]
    assert (target / "jieba.cache").is_file()  # 词典缓存写进了指定目录
    assert "SyntaxWarning" not in result.stderr  # jieba 导入时的告警被限定屏蔽了
    assert "Building prefix dict" not in result.stderr  # jieba 自己的 INFO 日志被关掉了


def test_loading_jieba_does_not_change_global_warning_filters() -> None:
    # 屏蔽 jieba 的 SyntaxWarning 只应发生在导入它的那一刻。如果泄漏成全局屏蔽，
    # 我们自己代码里将来出现的同类警告也会被悄悄吞掉
    import subprocess
    import sys

    code = (
        "import warnings\n"
        "before = list(warnings.filters)\n"
        "from app.ingest.tokenizer import to_tsv_tokens\n"
        "to_tsv_tokens('触发加载')\n"
        "added = [f for f in warnings.filters if f not in before and f[2] is SyntaxWarning]\n"
        "print(len(added))\n"
    )
    result = subprocess.run(
        [sys.executable, "-c", code], capture_output=True, text=True, timeout=60, check=False
    )
    assert result.returncode == 0, result.stderr
    assert result.stdout.strip() == "0"
