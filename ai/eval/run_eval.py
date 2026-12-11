"""评测：检索召回率、MRR、忠实度、答案正确率、首 token 耗时，以及相关度阈值的校准依据。

方法和取舍见 docs/adr/0008-eval-method.md。评测集和文档不在仓库里（来自真实项目），
用 --dataset 指向本机的文件。每条评测记录：
    {"id": "q01", "question": "...", "sources": ["文档名.pdf"], "evidence": ["证据短语"],
     "key_points": ["参考要点", ...]}
没有答案的问题 sources 为空列表。

用法（在 ai/ 目录下；先用 devtools.ingest_docs 把文档入库）：
    uv run python -m eval.run_eval --dataset /path/dataset.jsonl --database implmind_eval \
        --config clean_on=eval-clean --config clean_off=eval-raw --report ../docs/eval/xxx.md
"""

import argparse
import asyncio
import json
import random
import re
import sys
import time
from collections.abc import Sequence
from dataclasses import asdict, dataclass, field
from datetime import date
from pathlib import Path
from typing import Protocol

from app.chat.events import CitationsEvent, DoneEvent, ErrorEvent, TokenEvent
from app.chat.service import NO_RESULT_TEXT
from app.prompts.qa import PROMPT_VERSION
from app.retrieval.search import RetrievedChunk
from eval.judge import JUDGE_VERSION, Judge, Verdict, is_refusal
from eval.metrics import (
    evidence_hit,
    mean,
    percentile,
    recall_at_k,
    reciprocal_rank,
    recommend_threshold,
    threshold_table,
)

RETRIEVAL_DEPTH = 10  # MRR 看前 10 个，召回率看前 5 个
RECALL_K = 5


CASE_ID = re.compile(r"[a-z]{1,3}[0-9]{1,4}")  # q01、n01：编号会进入公开的报告，不能有含义
CONFIG_LABEL = re.compile(r"[A-Za-z0-9_-]{1,32}")  # 同上
REPO_ROOT = Path(__file__).resolve().parents[2]


class DatasetError(ValueError):
    """评测集格式不对。消息只含行号和字段名，不回显内容。"""


@dataclass(frozen=True)
class Case:
    id: str
    question: str
    sources: tuple[str, ...]
    evidence: tuple[str, ...]
    key_points: tuple[str, ...]

    @property
    def answerable(self) -> bool:
        return bool(self.sources)


def _string_list(row: dict, key: str, line: int) -> tuple[str, ...]:
    value = row.get(key, [])
    if not isinstance(value, list) or not all(isinstance(x, str) and x.strip() for x in value):
        raise DatasetError(f"第 {line} 行：{key} 必须是非空字符串的数组")
    return tuple(value)


def load_dataset(path: Path) -> list[Case]:
    cases: list[Case] = []
    seen: set[str] = set()
    for line_no, line in enumerate(path.read_text(encoding="utf-8").splitlines(), start=1):
        if not line.strip():
            continue
        try:
            row = json.loads(line)
        except json.JSONDecodeError as exc:
            raise DatasetError(f"第 {line_no} 行不是合法的 JSON") from exc
        if not isinstance(row, dict):
            raise DatasetError(f"第 {line_no} 行必须是 JSON 对象")
        case_id, question = row.get("id"), row.get("question")
        if not isinstance(case_id, str) or not case_id.strip():
            raise DatasetError(f"第 {line_no} 行：缺少 id")
        if not CASE_ID.fullmatch(case_id):
            raise DatasetError(f"第 {line_no} 行：id 的格式必须是 q01、n01 这样的编号")
        if case_id in seen:
            raise DatasetError(f"第 {line_no} 行：id 重复")
        if not isinstance(question, str) or not question.strip():
            raise DatasetError(f"第 {line_no} 行：缺少 question")
        case = Case(
            case_id,
            question.strip(),
            _string_list(row, "sources", line_no),
            _string_list(row, "evidence", line_no),
            _string_list(row, "key_points", line_no),
        )
        if case.answerable and not (case.evidence and case.key_points):
            raise DatasetError(f"第 {line_no} 行：有答案的问题必须有 evidence 和 key_points")
        if not case.answerable and case.evidence:
            raise DatasetError(f"第 {line_no} 行：没有答案的问题不应有 evidence")
        seen.add(case_id)
        cases.append(case)
    if not any(c.answerable for c in cases):
        raise DatasetError("评测集里没有任何有答案的问题")
    return cases


# ---------------------------------------------------------------------------
# 检索
# ---------------------------------------------------------------------------


class Retriever(Protocol):
    async def retrieve(
        self, query: str, kb_ids: Sequence[int], top_k: int | None = None
    ) -> list[RetrievedChunk]: ...


@dataclass
class RetrievalOutcome:
    chunks: list[RetrievedChunk]
    retrieval_ms: float
    doc_hits: list[bool] = field(default_factory=list)
    evidence_hits: list[bool] = field(default_factory=list)

    @property
    def top1(self) -> float | None:
        return self.chunks[0].score if self.chunks else None

    @property
    def key_score(self) -> float | None:
        """第一个含证据的切片的分数；前 RETRIEVAL_DEPTH 个里没有则为 None。"""
        for chunk, hit in zip(self.chunks, self.evidence_hits, strict=False):
            if hit:
                return chunk.score
        return None


async def retrieval_pass(
    retrieval: Retriever, kb_id: int, cases: Sequence[Case]
) -> dict[str, RetrievalOutcome]:
    outcomes = {}
    for case in cases:
        started = time.perf_counter()
        chunks = await retrieval.retrieve(case.question, [kb_id], RETRIEVAL_DEPTH)
        elapsed = (time.perf_counter() - started) * 1000
        outcomes[case.id] = RetrievalOutcome(
            chunks,
            elapsed,
            doc_hits=[c.doc_name in case.sources for c in chunks],
            evidence_hits=[
                evidence_hit(c.doc_name, c.content, case.sources, case.evidence) for c in chunks
            ],
        )
    return outcomes


# ---------------------------------------------------------------------------
# 生成
# ---------------------------------------------------------------------------


class Answerer(Protocol):
    def answer(self, query: str, kb_ids: Sequence[int], history=()): ...


@dataclass
class Generation:
    answer: str = ""
    citations: list[dict] = field(default_factory=list)
    ttft_ms: float | None = None
    total_ms: float = 0.0
    prompt_tokens: int | None = None
    completion_tokens: int | None = None
    error: str | None = None

    @property
    def short_circuit(self) -> bool:
        """没有达标的切片，没有调用大模型，直接返回了固定文案。"""
        return self.answer == NO_RESULT_TEXT


async def generate_once(chat: Answerer, kb_id: int, question: str) -> Generation:
    result = Generation()
    parts: list[str] = []
    started = time.perf_counter()
    async for event in chat.answer(question, [kb_id], []):
        if isinstance(event, TokenEvent):
            if result.ttft_ms is None:
                result.ttft_ms = (time.perf_counter() - started) * 1000
            parts.append(event.text)
        elif isinstance(event, CitationsEvent):
            result.citations = event.items
        elif isinstance(event, DoneEvent):
            result.prompt_tokens, result.completion_tokens = (
                event.prompt_tokens,
                event.completion_tokens,
            )
        elif isinstance(event, ErrorEvent):
            result.error = f"{event.code} {event.message}"
    result.total_ms = (time.perf_counter() - started) * 1000
    result.answer = "".join(parts)
    return result


async def generation_pass(
    chat: Answerer, kb_id: int, cases: Sequence[Case], repeat: int
) -> dict[str, list[Generation]]:
    """每个问题回答 repeat 次：第一次的回答用来评判，所有次数的耗时用来统计分位数。"""
    return {
        case.id: [await generate_once(chat, kb_id, case.question) for _ in range(repeat)]
        for case in cases
    }


# ---------------------------------------------------------------------------
# 评判
# ---------------------------------------------------------------------------


@dataclass
class Judged:
    faithful: Verdict | None = None
    correct: Verdict | None = None
    refusal_ok: bool | None = None


async def judge_pass(
    judge: Judge, cases: Sequence[Case], generations: dict[str, list[Generation]]
) -> dict[str, Judged]:
    results = {}
    for case in cases:
        first = generations[case.id][0]
        judged = Judged()
        if first.error or not first.answer.strip():
            results[case.id] = judged  # 生成失败：不评判，汇总里按失败计
            continue
        refused = is_refusal(first.answer)
        if not case.answerable:
            # 没有答案的问题，正确做法就是拒答。用规则判断，不需要裁判模型
            judged.refusal_ok = refused
        elif refused and not first.citations:
            # 完全拒答：说了"没找到"，也没有任何引用。含拒答话术但给出了带引用内容的回答
            # （比如两个子问题里只有一个找不到）不在此列，交给裁判逐条核对
            judged.correct = Verdict(
                0, "回答拒答，但知识库里有答案", {"covered": [False] * len(case.key_points)}
            )
        else:
            judged.correct = await judge.correctness(case.question, first.answer, case.key_points)
            cited = [c.get("content", "") for c in first.citations]
            judged.faithful = await judge.faithfulness(first.answer, cited)
        results[case.id] = judged
    return results


# ---------------------------------------------------------------------------
# 汇总
# ---------------------------------------------------------------------------


def _quantiles(values: list[float]) -> dict:
    return {"p50": percentile(values, 50), "p95": percentile(values, 95), "n": len(values)}


def summarize_config(
    label: str,
    clean_noise: bool,
    chunk_count: int,
    cases: Sequence[Case],
    retrievals: dict[str, RetrievalOutcome],
    generations: dict[str, list[Generation]],
    judged: dict[str, Judged],
) -> dict:
    answerable = [c for c in cases if c.answerable]

    def retrieval_metric(fn) -> float | None:
        return mean(fn(retrievals[c.id]) for c in answerable)

    def usable(verdicts: list[Verdict | None]) -> list[int]:
        return [v.score for v in verdicts if v is not None and v.score is not None]

    faithful = usable([judged[c.id].faithful for c in answerable if c.id in judged])
    correct = usable([judged[c.id].correct for c in answerable if c.id in judged])
    coverage = [
        mean(1.0 if x else 0.0 for x in v.detail["covered"])
        for c in answerable
        if (v := judged[c.id].correct) is not None and v.detail.get("covered")
    ]
    refusal = [
        judged[c.id].refusal_ok
        for c in cases
        if not c.answerable and judged[c.id].refusal_ok is not None
    ]
    judge_failures = sum(
        1
        for c in cases
        for v in (judged[c.id].faithful, judged[c.id].correct)
        if v is not None and v.score is None
    )
    # 生成失败：报错，或者没有任何回答。这类问题没有回答可评，不进各指标的分母，但要单独列出
    generation_failures = sum(
        1 for c in cases if generations[c.id][0].error or not generations[c.id][0].answer.strip()
    )

    llm_runs = [
        g for c in answerable for g in generations[c.id] if not g.error and not g.short_circuit
    ]

    per_question = []
    for case in cases:
        outcome, first, verdicts = retrievals[case.id], generations[case.id][0], judged[case.id]
        per_question.append(
            {
                "id": case.id,
                "answerable": case.answerable,
                "doc_hit5": recall_at_k(outcome.doc_hits, RECALL_K),
                "evidence_hit5": recall_at_k(outcome.evidence_hits, RECALL_K),
                "rr_evidence": reciprocal_rank(outcome.evidence_hits, RETRIEVAL_DEPTH),
                "top1": outcome.top1,
                "key_score": outcome.key_score,
                "faithful": verdicts.faithful.score if verdicts.faithful else None,
                "correct": (
                    verdicts.correct.score
                    if verdicts.correct
                    else (None if verdicts.refusal_ok is None else int(verdicts.refusal_ok))
                ),
                "ttft_ms": first.ttft_ms,
                "error": first.error,
            }
        )

    return {
        "label": label,
        "clean_noise": clean_noise,
        "chunks": chunk_count,
        "retrieval": {
            "recall5_doc": retrieval_metric(lambda o: float(recall_at_k(o.doc_hits, RECALL_K))),
            "recall5_evidence": retrieval_metric(
                lambda o: float(recall_at_k(o.evidence_hits, RECALL_K))
            ),
            "mrr_doc": retrieval_metric(lambda o: reciprocal_rank(o.doc_hits, RETRIEVAL_DEPTH)),
            "mrr_evidence": retrieval_metric(
                lambda o: reciprocal_rank(o.evidence_hits, RETRIEVAL_DEPTH)
            ),
        },
        "answers": {
            "faithfulness": mean(faithful),
            "faithfulness_n": len(faithful),
            "correctness": mean(correct),
            "correctness_n": len(correct),
            "coverage": mean(coverage),
            "coverage_n": len(coverage),
            "refusal_ok": mean(1.0 if r else 0.0 for r in refusal),
            "refusal_n": len(refusal),
            "judge_failures": judge_failures,
            "generation_failures": generation_failures,
        },
        "latency": {
            "retrieval_ms": _quantiles([o.retrieval_ms for o in retrievals.values()]),
            "ttft_ms": _quantiles([g.ttft_ms for g in llm_runs if g.ttft_ms is not None]),
            "total_ms": _quantiles([g.total_ms for g in llm_runs]),
        },
        "tokens": {
            "prompt_avg": mean(g.prompt_tokens for g in llm_runs if g.prompt_tokens is not None),
            "completion_avg": mean(
                g.completion_tokens for g in llm_runs if g.completion_tokens is not None
            ),
        },
        "per_question": per_question,
    }


def threshold_summary(
    cases: Sequence[Case], retrievals: dict[str, RetrievalOutcome]
) -> tuple[list[dict], float | None]:
    answerable = [c for c in cases if c.answerable]
    unanswerable = [c for c in cases if not c.answerable]
    rows = threshold_table(
        [retrievals[c.id].top1 or 0.0 for c in answerable],
        [retrievals[c.id].key_score for c in answerable],
        [retrievals[c.id].top1 or 0.0 for c in unanswerable],
    )
    return [asdict(r) for r in rows], recommend_threshold(rows)


def details_for_review(
    cases: Sequence[Case],
    retrievals: dict[str, RetrievalOutcome],
    generations: dict[str, list[Generation]],
    judged: dict[str, Judged],
) -> list[dict]:
    """逐题的详细内容（问题、回答、引用、裁判理由）。只写在本机，不进仓库。"""
    rows = []
    for case in cases:
        first, verdicts = generations[case.id][0], judged[case.id]
        rows.append(
            {
                "id": case.id,
                "question": case.question,
                "key_points": list(case.key_points),
                "answer": first.answer,
                "error": first.error,
                "retrieved": [
                    {
                        "doc": c.doc_name,
                        "heading": c.heading_path,
                        "page": c.page_no,
                        "score": c.score,
                        "doc_hit": d,
                        "evidence_hit": e,
                    }
                    for c, d, e in zip(
                        retrievals[case.id].chunks[:RECALL_K],
                        retrievals[case.id].doc_hits,
                        retrievals[case.id].evidence_hits,
                        strict=False,
                    )
                ],
                "cited": [
                    {
                        "index": c["index"],
                        "doc": c["docName"],
                        "page": c["pageNo"],
                        "content": c.get("content", ""),
                    }
                    for c in first.citations
                ],
                "faithful": asdict(verdicts.faithful) if verdicts.faithful else None,
                "correct": asdict(verdicts.correct) if verdicts.correct else None,
                "refusal_ok": verdicts.refusal_ok,
            }
        )
    return rows


REVIEW_SAMPLE_SIZE = 10
REVIEW_SEED = 20261211


def pick_review_sample(
    details_by_config: dict[str, list[dict]],
    size: int = REVIEW_SAMPLE_SIZE,
    seed: int = REVIEW_SEED,
) -> list[tuple[str, str]]:
    """从被裁判评过的回答（有答案的问题）里随机抽 size 条，供人工复核（ARCHITECTURE.md 12.2）。

    随机但可复现：同一份结果、同一个种子，抽到的永远是同一批。
    """
    judged = sorted(
        (label, row["id"])
        for label, rows in details_by_config.items()
        for row in rows
        if row["faithful"] is not None or row["correct"] is not None
    )
    # 只用于抽样，不涉及安全
    return sorted(random.Random(seed).sample(judged, min(size, len(judged))))  # noqa: S311


def render_review(
    details_by_config: dict[str, list[dict]],
    *,
    only: Sequence[tuple[str, str]] | None = None,
    title: str = "评测逐题复核",
    with_human_boxes: bool = False,
) -> str:
    """给人看的复核稿：每题的问题、回答、引用的原文、裁判结论和理由。

    only 给出时只列这些 (配置, 题号)。with_human_boxes 为真时，每题末尾留出人工判断的空位。
    """
    wanted = None if only is None else set(only)
    out = [f"# {title}（仅本机，不进仓库）", ""]
    for label, rows in details_by_config.items():
        rows = [r for r in rows if wanted is None or (label, r["id"]) in wanted]
        if not rows:
            continue
        out += [f"## {label}", ""]
        for r in rows:
            out += [f"### {r['id']}　{r['question']}", ""]
            out.append(
                f"**回答**：{r['answer'] or '（空）'}"
                + (f"　〔错误：{r['error']}〕" if r["error"] else "")
            )
            out.append("")
            out.append("**参考要点**：" + "；".join(r["key_points"]))
            out.append("")
            for item in r["cited"]:
                page = f"，第 {item['page']} 页" if item["page"] else ""
                out += [
                    f"**引用 [{item['index']}]**（{item['doc']}{page}）：",
                    "",
                    item["content"],
                    "",
                ]
            for name, key in (("忠实度", "faithful"), ("正确率", "correct")):
                v = r[key]
                if v:
                    out.append(f"- {name}：{v['score']}　{v['reason']}")
            if r["refusal_ok"] is not None:
                out.append(f"- 拒答是否正确（规则判断）：{r['refusal_ok']}")
            top = "；".join(
                f"{x['doc']}（{x['score']:.3f}{'，含证据' if x['evidence_hit'] else ''}）"
                for x in r["retrieved"]
            )
            out.append(f"- 检索前 {RECALL_K}：{top}")
            if with_human_boxes:
                out += ["", "**人工判断**：忠实 [ ] 是 [ ] 否　　正确 [ ] 是 [ ] 否　　备注：", ""]
            out.append("")
    return "\n".join(out)


# ---------------------------------------------------------------------------
# 编排
# ---------------------------------------------------------------------------


class KnowledgeBaseNotFound(Exception):
    """评测指定的知识库不存在（或已删除）。"""


async def lookup_kb(pool, name: str) -> tuple[int, int]:
    """按名称找知识库，返回 (id, 切片数)。"""
    async with pool.connection() as conn:
        row = await (
            await conn.execute(
                "SELECT id FROM knowledge_base WHERE name = %s AND deleted = false", (name,)
            )
        ).fetchone()
        if row is None:
            raise KnowledgeBaseNotFound(f"找不到知识库：{name}（先用 devtools.ingest_docs 入库）")
        count = await (
            await conn.execute("SELECT count(*) FROM chunk WHERE kb_id = %s", (row[0],))
        ).fetchone()
    return row[0], count[0]


class Judging(Protocol):
    async def faithfulness(self, answer: str, cited_chunks: Sequence[str]) -> Verdict: ...

    async def correctness(
        self, question: str, answer: str, key_points: Sequence[str]
    ) -> Verdict: ...


async def evaluate(
    *,
    cases: Sequence[Case],
    configs: Sequence[tuple[str, str]],
    clean_noise: dict[str, bool],
    retrieval: Retriever,
    chat: Answerer,
    judge: Judging,
    kb_lookup,
    repeat: int,
    no_judge: bool,
    progress=print,
) -> dict:
    """依次评测每个配置（一个知识库一个配置）。第一个配置用于阈值校准。"""
    summaries: list[dict] = []
    details: dict[str, list[dict]] = {}
    threshold_rows: list[dict] = []
    recommended: float | None = None
    primary_label: str | None = None
    for label, kb_name in configs:
        kb_id, chunk_count = await kb_lookup(kb_name)
        progress(f"[{label}] 检索……")
        retrievals = await retrieval_pass(retrieval, kb_id, cases)
        progress(f"[{label}] 生成（每题 {repeat} 次）……")
        generations = await generation_pass(chat, kb_id, cases, repeat)
        if no_judge:
            judged = {c.id: Judged() for c in cases}
        else:
            progress(f"[{label}] 评判……")
            judged = await judge_pass(judge, cases, generations)
        summaries.append(
            summarize_config(
                label,
                clean_noise.get(label, True),
                chunk_count,
                cases,
                retrievals,
                generations,
                judged,
            )
        )
        details[label] = details_for_review(cases, retrievals, generations, judged)
        if primary_label is None:
            primary_label = label
            threshold_rows, recommended = threshold_summary(cases, retrievals)
    return {
        "configs": summaries,
        "details": details,
        "threshold_table": threshold_rows,
        "threshold_recommendation": recommended,
        "threshold_config_label": primary_label,
    }


# ---------------------------------------------------------------------------
# 命令行
# ---------------------------------------------------------------------------


def parse_config(value: str) -> tuple[str, str]:
    label, sep, kb = value.partition("=")
    if not sep or not label.strip() or not kb.strip():
        raise argparse.ArgumentTypeError("--config 的格式是 标签=知识库名称")
    if not CONFIG_LABEL.fullmatch(label.strip()):
        raise argparse.ArgumentTypeError("--config 的标签只能含字母、数字、_ 和 -，最长 32 个字符")
    return label.strip(), kb.strip()


def parse_clean_noise(value: str) -> tuple[str, bool]:
    label, sep, state = value.partition(":")
    if not sep or not label.strip() or state.strip() not in ("on", "off"):
        raise argparse.ArgumentTypeError("--clean-noise 的格式是 标签:on 或 标签:off")
    return label.strip(), state.strip() == "on"


def positive_int(value: str) -> int:
    try:
        number = int(value)
    except ValueError:
        number = 0
    if number < 1:
        raise argparse.ArgumentTypeError("必须是不小于 1 的整数")
    return number


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        description="评测检索与问答质量（见 docs/adr/0008-eval-method.md）"
    )
    parser.add_argument("--dataset", type=Path, required=True)
    parser.add_argument("--database", help="评测用的数据库名，默认读取配置里的 POSTGRES_DB")
    parser.add_argument("--config", action="append", type=parse_config, required=True,
                        help="标签=知识库名称，可重复；第一个用于阈值校准")  # fmt: skip
    parser.add_argument("--repeat", type=positive_int, default=3,
                        help="每个问题回答几次（用于耗时分位数）")  # fmt: skip
    parser.add_argument("--threshold", type=float, help="相关度阈值，默认读取配置")
    parser.add_argument("--out-dir", type=Path, required=True, help="本机的结果目录（不进仓库）")
    parser.add_argument("--report", type=Path, help="Markdown 报告路径（只含汇总，可提交）")
    parser.add_argument("--no-judge", action="store_true", help="不调用裁判模型，只测检索和耗时")
    parser.add_argument("--clean-noise", action="append", type=parse_clean_noise, default=[],
                        help="标签:on|off，标明该配置入库时清洗是否开启（只用于报告）")  # fmt: skip
    return parser


async def _run(args: argparse.Namespace) -> dict:
    import openai

    from app.chat.service import ChatService
    from app.core.config import get_settings
    from app.core.db import create_pool
    from app.llm.chat import LlmClient
    from app.llm.embedding import EmbeddingClient
    from app.retrieval.search import VectorSearch
    from app.retrieval.service import RetrievalService
    from eval.judge import OpenAICompleter

    settings = get_settings()
    if args.database:
        settings = settings.model_copy(update={"postgres_db": args.database})
    threshold = args.threshold if args.threshold is not None else settings.relevance_threshold
    cases = load_dataset(args.dataset)

    pool = await create_pool(settings, min_size=1, max_size=4)
    embedder = EmbeddingClient.from_settings(settings)
    llm = LlmClient.from_settings(settings)
    judge_client = openai.AsyncOpenAI(
        base_url=settings.llm_base_url,
        api_key=settings.llm_api_key.get_secret_value(),
        timeout=60,
        max_retries=1,
    )
    completer = OpenAICompleter(
        judge_client, settings.llm_model, thinking_enabled=settings.llm_thinking_enabled
    )
    try:
        retrieval = RetrievalService(
            embedder, VectorSearch(pool, ef_search=settings.hnsw_ef_search), default_top_k=RECALL_K
        )
        result = await evaluate(
            cases=cases,
            configs=args.config,
            clean_noise=dict(args.clean_noise),
            retrieval=retrieval,
            chat=ChatService(retrieval, llm, relevance_threshold=threshold),
            judge=Judge(completer),
            kb_lookup=lambda name: lookup_kb(pool, name),
            repeat=args.repeat,
            no_judge=args.no_judge,
        )
    finally:
        await embedder.aclose()
        await llm.aclose()
        await judge_client.close()
        await pool.close()
    summary = {
        "date": date.today().isoformat(),
        "settings": {
            "embedding_model": settings.embedding_model,
            "llm_model": settings.llm_model,
            "judge_model": settings.llm_model,
            "chunk_size": settings.chunk_size,
            "chunk_overlap": settings.chunk_overlap,
            "top_k": RECALL_K,
            "threshold": threshold,
            "prompt_version": PROMPT_VERSION,
            "judge_version": JUDGE_VERSION,
            "thinking_enabled": settings.llm_thinking_enabled,
        },
        "dataset": {
            "answerable": sum(c.answerable for c in cases),
            "unanswerable": sum(not c.answerable for c in cases),
            "documents": len({s for c in cases for s in c.sources}),
        },
        "configs": result["configs"],
        "threshold_table": result["threshold_table"],
        "threshold_recommendation": result["threshold_recommendation"],
        "threshold_config_label": result["threshold_config_label"],
        "judge_tokens": None if args.no_judge else dict(completer.tokens),
    }
    return {"summary": summary, "details": result["details"]}


def write_results(result: dict, out_dir: Path, report: Path | None) -> None:
    from eval.report import render_report

    out_dir.mkdir(parents=True, exist_ok=True)
    files = {
        "summary.json": json.dumps(result["summary"], ensure_ascii=False, indent=2),
        "details.json": json.dumps(result["details"], ensure_ascii=False, indent=2),
        "review.md": render_review(result["details"]),
        "review-sample.md": render_review(
            result["details"],
            only=pick_review_sample(result["details"]),
            title=f"人工复核抽样（{REVIEW_SAMPLE_SIZE} 条）",
            with_human_boxes=True,
        ),
    }
    for name, text in files.items():
        path = out_dir / name
        path.write_text(text, encoding="utf-8")
        path.chmod(0o600)  # 含问题、回答和文档摘录，只有本人可读
    print(f"结果已写入 {out_dir}")
    if report:
        report.parent.mkdir(parents=True, exist_ok=True)
        report.write_text(render_report(result["summary"]), encoding="utf-8")
        print(f"报告已写入 {report}")


class OutputDirError(Exception):
    """结果目录不能放在仓库里。"""


def check_out_dir(path: Path) -> None:
    """结果目录里有问题、回答和文档摘录。放在仓库里，迟早会被 git add 带进公开仓库。"""
    resolved = path.resolve()
    if resolved == REPO_ROOT or REPO_ROOT in resolved.parents:
        raise OutputDirError(
            "--out-dir 不能在仓库里面（里面有问题、回答和文档摘录），请换一个仓库外的目录"
        )


def main(argv: list[str] | None = None) -> int:
    args = build_parser().parse_args(argv)
    try:
        check_out_dir(args.out_dir)  # 先检查：别等跑完昂贵的评测才发现写不了
        result = asyncio.run(_run(args))
    except (DatasetError, KnowledgeBaseNotFound, OutputDirError) as exc:
        print(f"错误：{exc}", file=sys.stderr)
        return 2
    write_results(result, args.out_dir, args.report)
    return 0


if __name__ == "__main__":
    sys.exit(main())
