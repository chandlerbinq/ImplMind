"""切分器。重点是"不变量"：无论输入是什么，输出都必须满足的性质。"""

import random
import string
import time

import pytest

from app.ingest.chunker import Chunk, _split_sentences, _to_units, chunk_blocks
from app.ingest.models import Block

P = ("手册", "3. 安装", "3.2 数据库配置")


def body_of(chunk: Chunk) -> str:
    """去掉第一行的标题路径，取出正文。"""
    return chunk.content.split("\n", 1)[1]


def run(text: str, *, size: int = 120, overlap: int = 30, path=P, page=None) -> list[Chunk]:
    return chunk_blocks([Block(text, path, page)], chunk_size=size, chunk_overlap=overlap)


def steps(n: int) -> str:
    return "".join(f"第{i}步：执行配置命令并确认结果。" for i in range(1, n + 1))


# ---------------------------------------------------------------------------
# 基本形态
# ---------------------------------------------------------------------------


def test_short_section_is_one_chunk_with_heading_prefix() -> None:
    chunks = run("先检查配置文件。", size=600, overlap=100)
    assert len(chunks) == 1
    c = chunks[0]
    assert c.content == "手册 > 3. 安装 > 3.2 数据库配置\n先检查配置文件。"
    assert c.heading_path == "手册 > 3. 安装 > 3.2 数据库配置"
    assert c.char_count == len(c.content)
    assert c.chunk_index == 0


def test_document_without_headings_is_prefixed_with_document_name_only() -> None:
    c = run("正文。", path=("手册",), size=600, overlap=100)[0]
    assert c.content == "手册\n正文。" and c.heading_path == "手册"


def test_page_number_is_carried_to_every_chunk() -> None:
    assert {c.page_no for c in run(steps(30), page=7)} == {7}
    assert run("没有页码", page=None)[0].page_no is None


def test_chunk_indexes_are_continuous_across_blocks() -> None:
    blocks = [Block(steps(30), ("A",)), Block("短内容", ("B",)), Block(steps(30), ("C",))]
    chunks = chunk_blocks(blocks, chunk_size=120, chunk_overlap=30)
    assert [c.chunk_index for c in chunks] == list(range(len(chunks)))
    assert chunks[0].heading_path == "A" and chunks[-1].heading_path == "C"


def test_empty_and_blank_blocks_produce_no_chunks() -> None:
    assert chunk_blocks([]) == []
    assert chunk_blocks([Block("", P), Block("  \n\t ", P)]) == []


# ---------------------------------------------------------------------------
# 长文本的切分
# ---------------------------------------------------------------------------


def test_body_never_exceeds_chunk_size() -> None:
    for c in run(steps(60), size=120, overlap=30):
        assert len(body_of(c)) <= 120


def test_chunks_end_on_sentence_boundaries_when_sentences_fit() -> None:
    chunks = run(steps(30), size=120, overlap=30)
    assert len(chunks) > 3
    for c in chunks:
        assert body_of(c).endswith("。")  # 没有句子被从中间切开


def test_adjacent_chunks_overlap_by_whole_sentences_within_limit() -> None:
    chunks = run(steps(30), size=120, overlap=30)
    for prev, nxt in zip(chunks, chunks[1:], strict=False):
        a, b = body_of(prev), body_of(nxt)
        shared = next((k for k in range(min(len(a), len(b)), 0, -1) if a.endswith(b[:k])), 0)
        assert 0 < shared <= 30  # 有重叠，且不超过 chunk_overlap
        assert b[:shared].startswith("第")  # 重叠从完整句子开头开始


def test_no_overlap_when_overlap_is_zero() -> None:
    chunks = run(steps(30), size=120, overlap=0)
    for prev, nxt in zip(chunks, chunks[1:], strict=False):
        assert not body_of(prev).endswith(body_of(nxt)[:5])


def test_every_sentence_appears_in_some_chunk_in_order() -> None:
    chunks = run(steps(40), size=120, overlap=30)
    joined = "".join(body_of(c) for c in chunks)
    positions = [joined.find(f"第{i}步：") for i in range(1, 41)]
    assert all(p >= 0 for p in positions)  # 没有丢内容
    assert positions == sorted(positions)  # 顺序没有乱


def test_overlap_is_dropped_when_it_leaves_no_room_for_the_next_sentence() -> None:
    # 构造：块 1 由 80 字 + 20 字两个句子填满 100；20 字的句子本该作为重叠带到块 2，
    # 但下一句 95 字，与 20 字重叠相加 115 > 100 放不下。必须丢掉重叠让新句子独立成块，
    # 而不是产出一个"只有重叠、没有新内容"的块，更不能原地踏步
    filler, tail, big = "甲" * 79 + "。", "乙" * 19 + "。", "丙" * 94 + "。"
    assert [len(u) for u in _to_units(filler + tail + big)] == [80, 20, 95]

    bodies = [body_of(c) for c in run(filler + tail + big, size=100, overlap=30)]

    assert bodies == [filler + tail, big]  # 块 2 就是新句子本身，没有带上乙句


def test_overlap_larger_than_a_single_chunk_of_short_sentences_terminates() -> None:
    chunks = run("甲。" * 500, size=60, overlap=59)
    assert 1 < len(chunks) < 2000
    assert all(len(body_of(c)) <= 60 for c in chunks)


# ---------------------------------------------------------------------------
# 没有标点的长文本：硬切
# ---------------------------------------------------------------------------


def test_text_without_punctuation_is_hard_split_with_overlap() -> None:
    text = "".join(random.Random(1).choice("甲乙丙丁戊己庚辛") for _ in range(1000))
    chunks = run(text, size=100, overlap=20)
    bodies = [body_of(c) for c in chunks]
    assert all(len(b) <= 100 for b in bodies)
    assert len(bodies) >= 10
    for prev, nxt in zip(bodies, bodies[1:], strict=False):
        assert prev[-20:] == nxt[:20]  # 硬切的相邻片段重叠 chunk_overlap 个字符


def test_hard_split_covers_the_whole_text() -> None:
    text = "".join(random.Random(2).choice("甲乙丙丁戊己庚辛") for _ in range(777))
    chunks = run(text, size=100, overlap=20)
    rebuilt = body_of(chunks[0])
    for c in chunks[1:]:
        rebuilt += body_of(c)[20:]
    assert rebuilt == text  # 去掉重叠后恰好拼回原文


def test_hard_split_prefers_comma_boundaries() -> None:
    text = ("这是一个没有句号但是有逗号的很长很长的配置说明，" * 20).rstrip("，")
    chunks = run(text, size=100, overlap=10)
    # 大部分块应该在逗号处结束，而不是随机切在词的中间
    assert sum(body_of(c).endswith("，") for c in chunks[:-1]) >= len(chunks) - 2


def test_long_url_or_token_does_not_loop_forever() -> None:
    chunks = run("https://example.com/" + "a" * 5000, size=100, overlap=20)
    assert 40 < len(chunks) < 200


# ---------------------------------------------------------------------------
# 句子与单元
# ---------------------------------------------------------------------------


@pytest.mark.parametrize(
    "text",
    [
        "你好。世界！这是什么？还有；分号。",
        "Hello world. This is a test! Really? Yes; ok.",
        "版本 3.2 升级到 v1.5.0 后修改 application.yml 配置。",
        "他说：“你好。”然后离开。",
        "多个符号！！！？？？……还有。。。",
        "第一行\n第二行\n\n第四行\n",
        "```\ndocker compose up -d\n```\n",
        "",
        "   ",
        "没有结束符",
    ],
)
def test_units_reassemble_to_the_original_text_exactly(text: str) -> None:
    assert "".join(_to_units(text)) == text


def test_ascii_dots_inside_numbers_and_filenames_do_not_split() -> None:
    assert _split_sentences("升级到 v1.5.0，修改 application.yml 与 3.2 节。") == [
        "升级到 v1.5.0，修改 application.yml 与 3.2 节。"
    ]


def test_ascii_sentence_end_requires_following_whitespace() -> None:
    assert _split_sentences("First. Second! Third?") == ["First. ", "Second! ", "Third?"]


def test_closing_quotes_stay_with_their_sentence() -> None:
    assert _split_sentences("他说：“好。”然后走了。") == ["他说：“好。”", "然后走了。"]


def test_lines_are_units_so_code_and_lists_keep_their_shape() -> None:
    body = "步骤如下：\n1. 安装 JDK\n2. 安装 PostgreSQL\n3. 启动服务\n" * 15
    chunks = run(body, size=100, overlap=20)
    for c in chunks:
        for line in body_of(c).splitlines():
            assert line in body  # 每一行都是原文里完整的一行，没有被切开


# ---------------------------------------------------------------------------
# 块的打包（PDF 相邻短页）
# ---------------------------------------------------------------------------


def test_small_adjacent_blocks_with_same_path_are_packed_with_first_page() -> None:
    blocks = [Block("第一页的内容。", P, 3), Block("第二页的内容。", P, 4)]
    chunks = chunk_blocks(blocks, chunk_size=600, chunk_overlap=100)
    assert len(chunks) == 1
    assert chunks[0].page_no == 3  # 页码取起始页
    assert "第一页" in chunks[0].content and "第二页" in chunks[0].content


def test_blocks_are_not_packed_when_the_result_would_exceed_chunk_size() -> None:
    blocks = [Block("甲" * 80, P, 1), Block("乙" * 80, P, 2)]
    chunks = chunk_blocks(blocks, chunk_size=100, chunk_overlap=10)
    assert [c.page_no for c in chunks] == [1, 2]  # 各自成块，页码不被污染


def test_blocks_with_different_paths_are_never_packed() -> None:
    blocks = [Block("甲", ("手册", "A"), 1), Block("乙", ("手册", "B"), 1)]
    assert [c.heading_path for c in chunk_blocks(blocks)] == ["手册 > A", "手册 > B"]


# ---------------------------------------------------------------------------
# 数据清洗与确定性
# ---------------------------------------------------------------------------


def test_nul_and_control_characters_are_removed() -> None:
    # PostgreSQL 的文本不能含 0x00：一个 NUL 就会让整份文档入库失败
    text = "数据库\x00连接\x01失败\x7f了。\x0b换行\x0c符。"
    body = body_of(run(text, size=600, overlap=100)[0])
    assert "\x00" not in body and "\x01" not in body and "\x7f" not in body
    assert body == "数据库连接失败了。换行符。"


def test_normal_whitespace_and_unicode_are_preserved() -> None:
    text = "命令：\n\tdocker run -d\n  含 emoji 🚀 与繁體字。"
    assert body_of(run(text, size=600, overlap=100)[0]) == text


def test_crlf_is_normalized_to_lf() -> None:
    assert "\r" not in body_of(run("第一行\r\n第二行\r第三行", size=600, overlap=100)[0])


def test_output_is_deterministic() -> None:
    # reindex 必须得到完全相同的 chunk 序列，入库才是幂等的（5.6）
    text = steps(50)
    assert run(text) == run(text)


# ---------------------------------------------------------------------------
# 参数校验
# ---------------------------------------------------------------------------


@pytest.mark.parametrize(("size", "overlap"), [(600, 600), (600, 700), (600, -1), (49, 0), (0, 0)])
def test_invalid_parameters_are_rejected(size: int, overlap: int) -> None:
    with pytest.raises(ValueError):
        chunk_blocks([Block("x", P)], chunk_size=size, chunk_overlap=overlap)


# ---------------------------------------------------------------------------
# 随机输入的不变量（模糊测试）
# ---------------------------------------------------------------------------

_ALPHABET = list("甲乙丙丁，。！？；：\n \t.,;!?abcXYZ019“”（）") + ["。\n", "\n\n", "  "]


@pytest.mark.parametrize("seed", range(40))
def test_invariants_hold_for_random_text(seed: int) -> None:
    rng = random.Random(seed)
    text = "".join(rng.choice(_ALPHABET) for _ in range(rng.randint(0, 1500)))
    size, overlap = rng.choice([(50, 0), (50, 10), (80, 79), (120, 30), (600, 100)])

    chunks = chunk_blocks([Block(text, P, 1)], chunk_size=size, chunk_overlap=overlap)

    for i, c in enumerate(chunks):
        assert c.chunk_index == i
        assert c.content.startswith("手册 > 3. 安装 > 3.2 数据库配置\n")
        assert len(body_of(c)) <= size
        assert body_of(c).strip() == body_of(c) and body_of(c)  # 不为空，首尾无空白
        assert c.char_count == len(c.content)
    # 内容不丢失：原文里出现过的每个非空白字符，都能在某个 chunk 里找到
    # （控制字符会被清除，本测试的字符表里没有）
    covered = "".join(body_of(c) for c in chunks)
    missing = {ch for ch in text if not ch.isspace() and ch not in covered}
    assert not missing, f"丢失了字符：{missing}"
    # 顺序与覆盖：忽略空白后，每个 chunk 的正文都是原文的一段连续子串，且这些子串在原文中
    # 的起点单调不减、合起来覆盖到原文末尾。（硬切会把词切开、空白在边缘被去掉，
    # 所以不能按"词"比较，要按去掉空白的字符序列比较。）
    squeezed = "".join(text.split())
    cursor = 0
    reached = 0
    for c in chunks:
        piece = "".join(body_of(c).split())
        at = squeezed.find(piece, cursor)
        assert at >= 0, f"chunk 不是原文的连续子串或顺序错乱：{piece[:20]!r}"
        cursor = at
        reached = max(reached, at + len(piece))
    if squeezed:
        assert reached == len(squeezed), "原文末尾没有被任何 chunk 覆盖"
    assert run_twice(text, size, overlap) == chunks  # 确定性


def run_twice(text: str, size: int, overlap: int) -> list[Chunk]:
    return chunk_blocks([Block(text, P, 1)], chunk_size=size, chunk_overlap=overlap)


# ---------------------------------------------------------------------------
# 性能：处理大文档必须是线性的（验收：100 页 PDF 入库 < 60 秒，其中不能被切分拖慢）
# ---------------------------------------------------------------------------


def test_one_megabyte_of_text_is_chunked_quickly() -> None:
    text = steps(50000)  # 约 1MB
    assert len(text) > 900_000
    started = time.perf_counter()
    chunks = chunk_blocks([Block(text, P)], chunk_size=600, chunk_overlap=100)
    elapsed = time.perf_counter() - started
    assert len(chunks) > 1000
    assert elapsed < 5, f"切分 1MB 文本用了 {elapsed:.1f}s，可能出现了二次复杂度"


def test_random_ascii_garbage_does_not_crash() -> None:
    rng = random.Random(99)
    text = "".join(rng.choice(string.printable) for _ in range(5000))
    assert chunk_blocks([Block(text, P)], chunk_size=100, chunk_overlap=20)
