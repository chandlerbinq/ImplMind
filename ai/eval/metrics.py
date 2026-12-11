"""评测指标的纯计算部分：不访问数据库和模型，容易充分测试。

指标定义见 docs/ARCHITECTURE.md 12.2 和 docs/adr/0008-eval-method.md。
"""

import math
from collections.abc import Iterable, Sequence
from dataclasses import dataclass

DEFAULT_THRESHOLD_GRID = tuple(round(0.20 + 0.025 * i, 3) for i in range(0, 25))  # 0.20 … 0.80


def mean(values: Iterable[float]) -> float | None:
    items = list(values)
    return sum(items) / len(items) if items else None


def percentile(values: Sequence[float], p: float) -> float | None:
    """最近秩法：n 个样本的 P95 是排序后第 ceil(0.95 n) 个。样本少时偏保守，接近最大值。"""
    if not values:
        return None
    if not 0 < p <= 100:
        raise ValueError("p 必须在 (0, 100] 内")
    ordered = sorted(values)
    rank = math.ceil(p / 100 * len(ordered))
    return ordered[rank - 1]


def recall_at_k(hits: Sequence[bool], k: int) -> bool:
    """前 k 个结果里是否有命中。"""
    return any(hits[:k])


def reciprocal_rank(hits: Sequence[bool], cutoff: int = 10) -> float:
    """第一个命中的位置的倒数；cutoff 之内没有命中则为 0。"""
    for rank, hit in enumerate(hits[:cutoff], start=1):
        if hit:
            return 1 / rank
    return 0.0


def doc_hit(doc_name: str, sources: Sequence[str]) -> bool:
    return doc_name in sources


def evidence_hit(
    doc_name: str, content: str, sources: Sequence[str], evidence: Sequence[str]
) -> bool:
    """比文档级命中更严：片段必须来自期望的文档，并且包含某条证据短语。"""
    return doc_hit(doc_name, sources) and any(e in content for e in evidence)


@dataclass(frozen=True)
class ThresholdRow:
    threshold: float
    answerable_reach: float  # 有答案的问题里，最高分达标、会交给大模型的比例
    key_chunk_kept: float  # 有答案的问题里，含证据的切片分数达标（没有被阈值过滤掉）的比例
    refusal_ok: float | None  # 没有答案的问题里，最高分不达标、被直接拒答的比例


def threshold_table(
    answerable_top1: Sequence[float],
    key_chunk_scores: Sequence[float | None],
    unanswerable_top1: Sequence[float],
    grid: Sequence[float] = DEFAULT_THRESHOLD_GRID,
) -> list[ThresholdRow]:
    """不同相关度阈值下的取舍。

    问答层的规则是"只有分数 >= 阈值的切片进入提示词，一个都没有就不调用大模型"，所以：
    - 有答案的问题，最高分低于阈值就会被误拒（answerable_reach 下降）；
      更细一点，含证据的那个切片低于阈值，即使其它切片达标，答案也缺了关键资料（key_chunk_kept）；
    - 没有答案的问题，最高分低于阈值才会被直接拒答（refusal_ok），否则要靠大模型自己说"没找到"。
    """
    rows = []
    for t in grid:
        rows.append(
            ThresholdRow(
                threshold=t,
                answerable_reach=_share(s >= t for s in answerable_top1),
                key_chunk_kept=_share(s is not None and s >= t for s in key_chunk_scores),
                refusal_ok=_share(s < t for s in unanswerable_top1) if unanswerable_top1 else None,
            )
        )
    return rows


def _share(flags: Iterable[bool]) -> float:
    items = list(flags)
    return sum(items) / len(items) if items else 0.0


def recommend_threshold(rows: Sequence[ThresholdRow], min_key_kept: float = 0.9) -> float | None:
    """在不让含证据的切片被过滤太多（key_chunk_kept >= min_key_kept）的前提下，取最高的阈值。

    阈值越高拒答越果断，但会误伤有答案的问题；这里把"不误伤"放在前面。
    没有任何阈值满足时返回 None。
    """
    acceptable = [r.threshold for r in rows if r.key_chunk_kept >= min_key_kept]
    return max(acceptable) if acceptable else None
