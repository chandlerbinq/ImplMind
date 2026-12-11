import pytest

from eval.metrics import (
    DEFAULT_THRESHOLD_GRID,
    ThresholdRow,
    doc_hit,
    evidence_hit,
    mean,
    percentile,
    recall_at_k,
    reciprocal_rank,
    recommend_threshold,
    threshold_table,
)

# ------------------------------------------------------------------ 平均与分位数


def test_mean() -> None:
    assert mean([1, 2, 3, 6]) == 3
    assert mean([]) is None
    assert mean(x for x in [0.5]) == 0.5


@pytest.mark.parametrize(
    ("values", "p", "expected"),
    [
        (list(range(1, 21)), 95, 19),  # n=20：第 ceil(19) = 19 个
        (list(range(1, 21)), 50, 10),
        (list(range(1, 101)), 95, 95),
        ([5], 95, 5),
        ([1, 2, 3, 4], 50, 2),  # ceil(0.5 × 4) = 2
        ([1, 2, 3, 4], 100, 4),
        ([4, 1, 3, 2], 75, 3),  # 无序输入
        ([1.5, 0.5], 1, 0.5),
        (list(range(1, 11)), 95, 10),  # 样本少时 P95 就是最大值
    ],
)
def test_percentile_is_nearest_rank(values: list[float], p: float, expected: float) -> None:
    assert percentile(values, p) == expected


def test_percentile_of_nothing_and_invalid_p() -> None:
    assert percentile([], 95) is None
    for bad in (0, -1, 100.1):
        with pytest.raises(ValueError):
            percentile([1, 2, 3], bad)


def test_percentile_does_not_modify_its_input() -> None:
    values = [3, 1, 2]
    percentile(values, 50)
    assert values == [3, 1, 2]


# ------------------------------------------------------------------ 召回与 MRR


@pytest.mark.parametrize(
    ("hits", "k", "expected"),
    [
        ([False, False, False, False, True], 5, True),
        ([False, False, False, False, True], 4, False),
        ([True], 5, True),
        ([], 5, False),
        ([False] * 3, 5, False),
        ([False, True, False], 1, False),
    ],
)
def test_recall_at_k(hits: list[bool], k: int, expected: bool) -> None:
    assert recall_at_k(hits, k) is expected


@pytest.mark.parametrize(
    ("hits", "expected"),
    [
        ([True, False], 1.0),
        ([False, False, True], 1 / 3),
        ([False, True, True], 1 / 2),
        ([False, False], 0.0),
        ([], 0.0),
    ],
)
def test_reciprocal_rank(hits: list[bool], expected: float) -> None:
    assert reciprocal_rank(hits) == pytest.approx(expected)


def test_reciprocal_rank_ignores_hits_beyond_the_cutoff() -> None:
    hits = [False] * 10 + [True]
    assert reciprocal_rank(hits, cutoff=10) == 0.0
    assert reciprocal_rank(hits, cutoff=11) == pytest.approx(1 / 11)


def test_doc_hit_and_evidence_hit() -> None:
    sources = ["甲.pdf", "乙.md"]
    assert doc_hit("甲.pdf", sources) and not doc_hit("丙.pdf", sources)
    assert doc_hit("乙.md", sources)
    assert not doc_hit("甲", sources)  # 精确匹配，不是子串

    assert evidence_hit("甲.pdf", "含有证据短语的片段", sources, ["证据短语"])
    assert evidence_hit("甲.pdf", "含有第二条的片段", sources, ["不存在", "第二条"])
    assert not evidence_hit("甲.pdf", "没有任何证据", sources, ["证据短语"])
    assert not evidence_hit("丙.pdf", "含有证据短语的片段", sources, ["证据短语"])  # 文档不对
    assert not evidence_hit("甲.pdf", "含有证据短语的片段", sources, [])  # 没有证据条目就没有命中


# ------------------------------------------------------------------ 阈值取舍


def test_default_grid() -> None:
    assert DEFAULT_THRESHOLD_GRID[0] == 0.2 and DEFAULT_THRESHOLD_GRID[-1] == 0.8
    assert len(DEFAULT_THRESHOLD_GRID) == 25
    assert all(len(str(t)) <= 5 for t in DEFAULT_THRESHOLD_GRID)  # 没有 0.30000000000000004


def rows_for(answerable, key, unanswerable, grid):
    return {r.threshold: r for r in threshold_table(answerable, key, unanswerable, grid)}


def test_threshold_table_counts_each_side_of_the_boundary() -> None:
    rows = rows_for(
        answerable=[0.8, 0.6, 0.5, 0.4],
        key=[0.8, 0.6, 0.45, None],
        unanswerable=[0.45, 0.3, 0.2],
        grid=[0.3, 0.5, 0.7],
    )
    assert rows[0.3] == ThresholdRow(
        0.3, 1.0, 0.75, pytest.approx(1 / 3)
    )  # 无答案里只有 0.2 低于 0.3
    assert rows[0.5].answerable_reach == 0.75  # 0.8 0.6 0.5 达标（等于阈值算达标）
    assert rows[0.5].key_chunk_kept == 0.5  # 0.8 0.6
    assert rows[0.5].refusal_ok == 1.0  # 0.45 0.3 0.2 都低于 0.5
    assert rows[0.7].answerable_reach == 0.25


def test_the_threshold_itself_counts_as_reaching_it() -> None:
    row = threshold_table([0.5], [0.5], [0.5], [0.5])[0]
    assert row.answerable_reach == 1.0 and row.key_chunk_kept == 1.0
    assert row.refusal_ok == 0.0  # 无答案的最高分恰好等于阈值：达标，不会被直接拒答


def test_a_missing_key_chunk_is_never_kept() -> None:
    row = threshold_table([0.9, 0.9], [0.9, None], [], [0.0])[0]
    assert row.key_chunk_kept == 0.5


def test_without_unanswerable_questions_refusal_is_unknown() -> None:
    assert threshold_table([0.9], [0.9], [], [0.5])[0].refusal_ok is None


def test_without_answerable_questions_nothing_is_reached() -> None:
    row = threshold_table([], [], [0.1], [0.5])[0]
    assert (row.answerable_reach, row.key_chunk_kept, row.refusal_ok) == (0.0, 0.0, 1.0)


def test_recommended_threshold_is_the_highest_that_keeps_the_key_chunks() -> None:
    rows = threshold_table(
        [0.8, 0.7, 0.6, 0.5, 0.4, 0.3, 0.3, 0.3, 0.3, 0.3],
        [0.8, 0.7, 0.6, 0.5, 0.4, 0.3, 0.3, 0.3, 0.3, 0.3],
        [0.2],
        [0.1, 0.2, 0.3, 0.4, 0.5],
    )
    assert recommend_threshold(rows, 0.9) == 0.3  # 0.4 时只保留 5/10
    assert recommend_threshold(rows, 0.5) == 0.4
    assert recommend_threshold(rows, 1.0) == 0.3


def test_no_acceptable_threshold() -> None:
    rows = threshold_table([0.5], [None], [0.1], [0.1, 0.2])
    assert recommend_threshold(rows, 0.9) is None
