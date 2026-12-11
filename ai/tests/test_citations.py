import pytest

from app.chat.citations import build_citations, referenced_indexes
from app.prompts.qa import NOT_FOUND_PHRASE, SYSTEM_PROMPT
from app.retrieval.search import RetrievedChunk


def chunk(n: int, **kwargs) -> RetrievedChunk:
    base = dict(
        chunk_id=100 + n,
        doc_id=10 + n,
        doc_name=f"文档{n}.pdf",
        content=f"内容{n}",
        heading_path=f"标题{n}",
        page_no=n,
        score=0.9,
    )
    return RetrievedChunk(**{**base, **kwargs})


CHUNKS = [chunk(1), chunk(2), chunk(3)]


@pytest.mark.parametrize(
    ("answer", "expected"),
    [
        ("先装依赖[1]，再启动[2]。", [1, 2]),
        ("[3] 然后 [1]", [1, 3]),  # 从小到大，不按出现顺序
        ("见[1][1][1]", [1]),  # 去重
        ("见[1,3]", [1, 3]),
        ("见[1, 2, 3]", [1, 2, 3]),
        ("见【2】", [2]),
        ("见[2，3]", [2, 3]),
        ("见[1、2]", [1, 2]),
        ("没有任何标注", []),
        ("", []),
        ("编造的编号[7]", []),  # 越界
        ("[0] 不是有效编号", []),
        ("部分有效[2][9]", [2]),  # 只保留有效的
        ("列表[1,9]", [1]),
        ("[99999999999999999999999]", []),  # 极大的数不会出错
        ("数组 a[i] 与 b[1.5]", []),
    ],
)
def test_referenced_indexes(answer: str, expected: list[int]) -> None:
    assert referenced_indexes(answer, 3) == expected


def test_boundaries_of_valid_numbers() -> None:
    assert referenced_indexes("[1][3]", 3) == [1, 3]
    assert referenced_indexes("[4]", 3) == []
    assert referenced_indexes("[1]", 0) == []


def test_only_marked_chunks_are_cited() -> None:
    items = build_citations("先装依赖[2]。", CHUNKS)
    assert [i["index"] for i in items] == [2]
    assert items[0]["chunkId"] == "102"


def test_citation_item_has_the_documented_fields() -> None:
    (item,) = build_citations("见[1]", [chunk(1, page_no=12, heading_path="部署手册 > 3. 安装")])
    assert item == {
        "index": 1,
        "chunkId": "101",
        "docId": "11",
        "docName": "文档1.pdf",
        "pageNo": 12,
        "headingPath": "部署手册 > 3. 安装",
        "content": "内容1",
    }
    assert isinstance(item["chunkId"], str) and isinstance(item["docId"], str)


def test_missing_page_and_heading_are_null() -> None:
    (item,) = build_citations("见[1]", [chunk(1, page_no=None, heading_path=None)])
    assert item["pageNo"] is None
    assert item["headingPath"] is None


def test_without_any_valid_marker_all_chunks_are_cited() -> None:
    for answer in ["没有标注的回答", "", "编造[8]"]:
        items = build_citations(answer, CHUNKS)
        assert [i["index"] for i in items] == [1, 2, 3]


def test_index_matches_the_position_in_the_prompt() -> None:
    items = build_citations("[3][1]", CHUNKS)
    assert [(i["index"], i["content"]) for i in items] == [(1, "内容1"), (3, "内容3")]


def test_no_chunks_means_no_citations() -> None:
    assert build_citations("[1]", []) == []


# ------------------------------------------------------------------ 回答"没找到"时不列引用


def test_the_not_found_phrase_is_the_one_the_system_prompt_tells_the_model_to_use() -> None:
    assert NOT_FOUND_PHRASE == "资料中没有找到相关信息"
    assert f'"{NOT_FOUND_PHRASE}"' in SYSTEM_PROMPT.replace("{not_found}", NOT_FOUND_PHRASE)
    assert "{not_found}" in SYSTEM_PROMPT  # 提示词引用的是常量，不是另写一份文字


@pytest.mark.parametrize(
    "answer",
    [
        NOT_FOUND_PHRASE,
        f"{NOT_FOUND_PHRASE}。",
        f"{NOT_FOUND_PHRASE}。现有资料只涉及服务安装和故障排查，没有天气信息。",
        f"抱歉，{NOT_FOUND_PHRASE}。",
        f"编造的编号[9]，{NOT_FOUND_PHRASE}",  # 越界标注不算有效标注
    ],
)
def test_no_citations_when_the_answer_says_nothing_was_found(answer: str) -> None:
    assert build_citations(answer, CHUNKS) == []


def test_marked_chunks_are_still_cited_when_the_answer_also_mentions_not_found() -> None:
    answer = f"关于端口，{NOT_FOUND_PHRASE}；但资料 2 说明了超时设置[2]。"
    assert [i["index"] for i in build_citations(answer, CHUNKS)] == [2]


def test_other_answers_without_markers_still_fall_back_to_all_chunks() -> None:
    answer = "资料中没有明确说明，但通常需要先重启服务。"  # 近似但不是固定话术
    assert [i["index"] for i in build_citations(answer, CHUNKS)] == [1, 2, 3]


def test_an_absurdly_long_number_in_brackets_is_not_a_citation_and_does_not_raise() -> None:
    """int() 对超过 4300 位的数字串会抛 ValueError；模型输出这样的标注不能让问答失败。"""
    answer = "先执行 rpm -e。[1]" + "[" + "9" * 5000 + "]"
    assert referenced_indexes(answer, 3) == [1]
    assert referenced_indexes("[" + "9" * 5000 + "]", 3) == []


@pytest.mark.parametrize(
    ("answer", "expected"),
    [
        ("见[000003]", [3]),  # 6 位以内照常解析
        ("见[1234567]", []),  # 7 位：不是标注（也一定越界）
        ("见[1,2222222]", []),  # 列表里有一个超长数字，整个标注不成立
    ],
)
def test_marker_numbers_have_at_most_six_digits(answer: str, expected: list[int]) -> None:
    assert referenced_indexes(answer, 3) == expected
