import argparse
import asyncio
import json
import stat
from pathlib import Path

import pytest

from app.chat.events import CitationsEvent, DoneEvent, ErrorEvent, TokenEvent
from app.chat.service import NO_RESULT_TEXT
from app.retrieval.search import RetrievedChunk
from eval import run_eval
from eval.judge import Judge, Verdict
from eval.run_eval import (
    REPO_ROOT,
    Case,
    DatasetError,
    Generation,
    Judged,
    KnowledgeBaseNotFound,
    RetrievalOutcome,
    build_parser,
    check_out_dir,
    details_for_review,
    evaluate,
    generate_once,
    generation_pass,
    judge_pass,
    load_dataset,
    lookup_kb,
    main,
    parse_clean_noise,
    parse_config,
    pick_review_sample,
    positive_int,
    render_review,
    retrieval_pass,
    summarize_config,
    threshold_summary,
    write_results,
)
from tests.db_helpers import add_chunk, seed
from tests.fakes import vector_for

# ------------------------------------------------------------------ 造数据


def case(case_id: str = "q01", *, answerable: bool = True, **overrides) -> Case:
    base = {
        "id": case_id,
        "question": f"问题-{case_id}",
        "sources": ("甲.pdf",) if answerable else (),
        "evidence": ("证据甲",) if answerable else (),
        "key_points": ("要点一", "要点二") if answerable else (),
    }
    return Case(**{**base, **overrides})


def rc(doc: str, content: str, score: float, n: int = 1) -> RetrievedChunk:
    return RetrievedChunk(
        chunk_id=n,
        doc_id=n,
        doc_name=doc,
        content=content,
        heading_path=f"标题{n}",
        page_no=n,
        score=score,
    )


def write_dataset(tmp_path: Path, *rows: object) -> Path:
    path = tmp_path / "dataset.jsonl"
    path.write_text("\n".join(r if isinstance(r, str) else json.dumps(r) for r in rows) + "\n")
    return path


def good_row(case_id: str = "q01", **overrides) -> dict:
    base = {
        "id": case_id,
        "question": "怎么卸载？",
        "sources": ["甲.pdf"],
        "evidence": ["rpm -e"],
        "key_points": ["先停服务", "再卸载"],
    }
    return {**base, **overrides}


# ------------------------------------------------------------------ 评测集


def test_load_dataset_reads_answerable_and_unanswerable_cases(tmp_path: Path) -> None:
    path = write_dataset(
        tmp_path,
        good_row("q01"),
        "",  # 空行跳过
        {"id": "n01", "question": "  公司食堂几点开饭？ "},
    )
    cases = load_dataset(path)
    assert [c.id for c in cases] == ["q01", "n01"]
    assert cases[0].answerable and cases[0].sources == ("甲.pdf",)
    assert cases[0].evidence == ("rpm -e",) and cases[0].key_points == ("先停服务", "再卸载")
    assert not cases[1].answerable
    assert cases[1].question == "公司食堂几点开饭？"  # 去掉首尾空白
    assert cases[1].sources == () and cases[1].evidence == () and cases[1].key_points == ()


@pytest.mark.parametrize(
    ("row", "expected"),
    [
        ("{不是json", "第 2 行不是合法的 JSON"),
        ("[1, 2]", "第 2 行必须是 JSON 对象"),
        ({"question": "q"}, "第 2 行：缺少 id"),
        ({"id": "  ", "question": "q"}, "第 2 行：缺少 id"),
        ({"id": 5, "question": "q"}, "第 2 行：缺少 id"),
        (good_row("q01"), "第 2 行：id 重复"),
        (good_row("q02", question=""), "第 2 行：缺少 question"),
        (good_row("q02", question=7), "第 2 行：缺少 question"),
        (good_row("q02", question="  \t "), "第 2 行：缺少 question"),
        (good_row("q02", sources=["甲.pdf", "   "]), "第 2 行：sources 必须是非空字符串的数组"),
        (good_row("q02", sources="甲.pdf"), "第 2 行：sources 必须是非空字符串的数组"),
        (good_row("q02", sources=["甲.pdf", ""]), "第 2 行：sources 必须是非空字符串的数组"),
        (good_row("q02", evidence=[1]), "第 2 行：evidence 必须是非空字符串的数组"),
        (good_row("q02", key_points=None), "第 2 行：key_points 必须是非空字符串的数组"),
        (good_row("q02", evidence=[]), "有答案的问题必须有 evidence 和 key_points"),
        (good_row("q02", key_points=[]), "有答案的问题必须有 evidence 和 key_points"),
        (
            good_row("n02", sources=[], key_points=[]),
            "没有答案的问题不应有 evidence",
        ),
    ],
)
def test_load_dataset_rejects_malformed_rows(tmp_path: Path, row: object, expected: str) -> None:
    path = write_dataset(tmp_path, good_row("q01"), row)
    with pytest.raises(DatasetError, match=expected):
        load_dataset(path)


@pytest.mark.parametrize(
    "bad_id",
    ["客户A-部署手册", "Q01", "q", "01", "q12345", "abcd1", "q_01", "q01 ", "q-1", "../q01"],
)
def test_case_ids_must_be_plain_numbers_because_they_reach_the_public_report(
    tmp_path: Path, bad_id: str
) -> None:
    with pytest.raises(DatasetError, match="id 的格式必须是 q01、n01 这样的编号"):
        load_dataset(write_dataset(tmp_path, good_row(bad_id)))


def test_an_invalid_case_id_is_not_echoed_in_the_error(tmp_path: Path) -> None:
    with pytest.raises(DatasetError) as info:
        load_dataset(write_dataset(tmp_path, good_row("客户A-部署手册")))
    assert "客户A" not in str(info.value)


@pytest.mark.parametrize("good_id", ["q1", "q01", "n03", "ab12", "abc1234"])
def test_plain_case_ids_are_accepted(tmp_path: Path, good_id: str) -> None:
    assert load_dataset(write_dataset(tmp_path, good_row(good_id)))[0].id == good_id


def test_dataset_errors_never_echo_the_row_content(tmp_path: Path) -> None:
    secret = "客户现场的机密问题-ZX9Q"
    for row in (
        f'{{"id": "q9", "question": "{secret}"',  # 截断的 JSON
        {"id": "q9", "question": secret, "sources": [secret, 3]},
        {"id": "q9", "question": secret, "sources": [secret], "evidence": []},
    ):
        with pytest.raises(DatasetError) as info:
            load_dataset(write_dataset(tmp_path, good_row("q01"), row))
        assert secret not in str(info.value)


def test_a_dataset_without_answerable_questions_is_rejected(tmp_path: Path) -> None:
    with pytest.raises(DatasetError, match="没有任何有答案的问题"):
        load_dataset(write_dataset(tmp_path, {"id": "n01", "question": "无关问题"}))
    with pytest.raises(DatasetError, match="没有任何有答案的问题"):
        load_dataset(write_dataset(tmp_path, ""))


# ------------------------------------------------------------------ 检索


class FakeRetriever:
    def __init__(self, by_query: dict[str, list[RetrievedChunk]] | None = None) -> None:
        self._by_query = by_query or {}
        self.calls: list[tuple[str, list[int], int | None]] = []

    async def retrieve(self, query, kb_ids, top_k=None):
        self.calls.append((query, list(kb_ids), top_k))
        return list(self._by_query.get(query, []))


async def test_retrieval_pass_marks_document_and_evidence_hits() -> None:
    q1 = case("q01")
    chunks = [
        rc("乙.pdf", "含证据甲但文档不对", 0.8, 1),  # 文档不对
        rc("甲.pdf", "文档对，没有证据", 0.7, 2),  # 文档对，证据没有
        rc("甲.pdf", "这里有证据甲", 0.6, 3),  # 都对
    ]
    retriever = FakeRetriever({q1.question: chunks})
    outcomes = await retrieval_pass(retriever, 42, [q1])
    outcome = outcomes["q01"]
    assert outcome.doc_hits == [False, True, True]
    assert outcome.evidence_hits == [False, False, True]
    assert outcome.top1 == 0.8
    assert outcome.key_score == 0.6
    assert outcome.retrieval_ms >= 0


async def test_retrieval_pass_asks_for_ten_chunks_in_the_given_knowledge_base() -> None:
    retriever = FakeRetriever()
    await retrieval_pass(retriever, 42, [case("q01"), case("q02")])
    assert retriever.calls == [("问题-q01", [42], 10), ("问题-q02", [42], 10)]


async def test_retrieval_time_is_measured_in_milliseconds() -> None:
    class SlowRetriever(FakeRetriever):
        async def retrieve(self, query, kb_ids, top_k=None):
            await asyncio.sleep(0.05)
            return []

    outcome = (await retrieval_pass(SlowRetriever(), 1, [case("q01")]))["q01"]
    assert 40 <= outcome.retrieval_ms < 5000


async def test_retrieval_pass_with_no_results() -> None:
    outcome = (await retrieval_pass(FakeRetriever(), 1, [case("q01")]))["q01"]
    assert outcome.chunks == [] and outcome.top1 is None and outcome.key_score is None


def test_key_score_is_the_first_chunk_with_evidence_and_none_without() -> None:
    chunks = [rc("甲.pdf", "a", 0.9), rc("甲.pdf", "b", 0.8), rc("甲.pdf", "c", 0.7)]
    assert RetrievalOutcome(chunks, 1.0, [], [False, True, True]).key_score == 0.8
    assert RetrievalOutcome(chunks, 1.0, [], [False, False, False]).key_score is None
    assert RetrievalOutcome(chunks, 1.0, [], [True, False, False]).key_score == 0.9


# ------------------------------------------------------------------ 生成


class FakeChat:
    """按问题返回脚本里的事件；脚本里的数字表示先睡多少秒，用来模拟向量化、检索、模型的耗时。"""

    def __init__(self, scripts: dict[str, list] | None = None, default: list | None = None):
        self._scripts = scripts or {}
        self._default = default or []
        self.calls: list[tuple[str, list[int], list]] = []

    async def answer(self, query, kb_ids, history=()):
        self.calls.append((query, list(kb_ids), list(history)))
        for item in self._scripts.get(query, self._default):
            if isinstance(item, float):
                await asyncio.sleep(item)
            else:
                yield item


CITES = [{"index": 1, "docName": "甲.pdf", "pageNo": 3, "content": "引用原文"}]


async def test_generate_once_collects_the_answer_citations_and_usage() -> None:
    chat = FakeChat(
        default=[
            TokenEvent("先停止服务，"),
            TokenEvent("再卸载。[1]"),
            CitationsEvent(CITES),
            DoneEvent(1200, 80, 5),
        ]
    )
    result = await generate_once(chat, 7, "怎么卸载？")
    assert result.answer == "先停止服务，再卸载。[1]"
    assert result.citations == CITES
    assert (result.prompt_tokens, result.completion_tokens) == (1200, 80)
    assert result.error is None
    assert chat.calls == [("怎么卸载？", [7], [])]


async def test_first_token_time_counts_from_the_start_of_the_request() -> None:
    """首 token 时间包含第一个事件之前的全部工作（向量化、查库、大模型排队）。"""
    chat = FakeChat(default=[0.05, TokenEvent("甲"), 0.05, TokenEvent("乙"), DoneEvent(1, 1, 0)])
    result = await generate_once(chat, 1, "q")
    assert result.ttft_ms is not None
    assert 40 <= result.ttft_ms < result.total_ms
    assert result.total_ms - result.ttft_ms >= 40


async def test_first_token_time_is_taken_from_the_first_token_only() -> None:
    chat = FakeChat(default=[TokenEvent("甲"), 0.05, TokenEvent("乙")])
    result = await generate_once(chat, 1, "q")
    assert result.ttft_ms is not None and result.ttft_ms < 40
    assert result.total_ms >= 40


async def test_generate_once_records_an_error_event_and_has_no_first_token() -> None:
    chat = FakeChat(default=[ErrorEvent(50002, "模型调用失败")])
    result = await generate_once(chat, 1, "q")
    assert result.error == "50002 模型调用失败"
    assert result.ttft_ms is None and result.answer == ""


async def test_generate_once_keeps_unknown_usage_as_none() -> None:
    chat = FakeChat(default=[TokenEvent("甲"), DoneEvent(None, None, 3)])
    result = await generate_once(chat, 1, "q")
    assert result.prompt_tokens is None and result.completion_tokens is None


def test_a_fixed_no_result_answer_is_recognised_as_a_short_circuit() -> None:
    assert Generation(answer=NO_RESULT_TEXT).short_circuit
    assert not Generation(answer=NO_RESULT_TEXT + "。").short_circuit
    assert not Generation(answer="").short_circuit


async def test_generation_pass_repeats_every_question() -> None:
    chat = FakeChat(default=[TokenEvent("答"), DoneEvent(1, 1, 0)])
    results = await generation_pass(chat, 9, [case("q01"), case("n01", answerable=False)], 3)
    assert list(results) == ["q01", "n01"]
    assert all(len(runs) == 3 for runs in results.values())
    assert [c[0] for c in chat.calls] == ["问题-q01"] * 3 + ["问题-n01"] * 3
    assert all(c[1] == [9] for c in chat.calls)


# ------------------------------------------------------------------ 评判


class FakeJudge:
    def __init__(self, faithful: Verdict | None = None, correct: Verdict | None = None) -> None:
        self.faithful = faithful or Verdict(1, "有依据")
        self.correct = correct or Verdict(1, "正确", {"covered": [True, True]})
        self.faithfulness_calls: list[tuple[str, list[str]]] = []
        self.correctness_calls: list[tuple[str, str, list[str]]] = []

    async def faithfulness(self, answer, cited_chunks):
        self.faithfulness_calls.append((answer, list(cited_chunks)))
        return self.faithful

    async def correctness(self, question, answer, key_points):
        self.correctness_calls.append((question, answer, list(key_points)))
        return self.correct


def gen(answer: str, *, citations=None, error: str | None = None) -> Generation:
    return Generation(
        answer=answer, citations=citations if citations is not None else [], error=error
    )


async def test_judge_pass_judges_an_ordinary_answer_against_its_citations() -> None:
    judge = FakeJudge()
    cites = [{"content": "原文一"}, {"content": "原文二"}]
    generations = {"q01": [gen("答案[1][2]", citations=cites), gen("别的回答")]}
    results = await judge_pass(judge, [case("q01")], generations)
    assert results["q01"].faithful is judge.faithful
    assert results["q01"].correct is judge.correct
    assert results["q01"].refusal_ok is None
    # 只评判第一次的回答；参考要点和引用原文原样交给裁判
    assert judge.correctness_calls == [("问题-q01", "答案[1][2]", ["要点一", "要点二"])]
    assert judge.faithfulness_calls == [("答案[1][2]", ["原文一", "原文二"])]


@pytest.mark.parametrize(
    "bad", [gen("", error="50002 模型调用失败"), gen("答案", error="x"), gen(" \n")]
)
async def test_judge_pass_skips_failed_or_empty_generations(bad: Generation) -> None:
    judge = FakeJudge()
    results = await judge_pass(
        judge,
        [case("q01"), case("n01", answerable=False)],
        {
            "q01": [bad],
            "n01": [bad],
        },
    )
    assert results["q01"] == Judged() and results["n01"] == Judged()
    assert judge.correctness_calls == [] and judge.faithfulness_calls == []


@pytest.mark.parametrize(
    ("answer", "expected"),
    [
        ("资料中没有找到相关信息。", True),
        (NO_RESULT_TEXT, True),
        ("先执行 rpm -e 卸载。[1]", False),  # 有答案的问题以外，编造了内容
    ],
)
async def test_an_unanswerable_question_is_judged_by_rule_not_by_the_judge(
    answer: str, expected: bool
) -> None:
    judge = FakeJudge()
    results = await judge_pass(judge, [case("n01", answerable=False)], {"n01": [gen(answer)]})
    assert results["n01"] == Judged(refusal_ok=expected)
    assert judge.correctness_calls == [] and judge.faithfulness_calls == []


async def test_refusing_an_answerable_question_is_incorrect_without_asking_the_judge() -> None:
    judge = FakeJudge()
    results = await judge_pass(judge, [case("q01")], {"q01": [gen(NO_RESULT_TEXT)]})
    verdict = results["q01"].correct
    assert verdict is not None and verdict.score == 0
    assert results["q01"].faithful is None
    assert judge.correctness_calls == [] and judge.faithfulness_calls == []


async def test_a_partial_refusal_with_citations_is_still_judged() -> None:
    """一个子问题找不到、另一个给出了带引用的步骤：不是"完全拒答"，要交给裁判逐条核对。"""
    judge = FakeJudge(correct=Verdict(1, "要点齐全", {"covered": [True, True]}))
    partial = gen("第一问：资料中没有找到相关信息。第二问：执行 rpm -e。[1]", citations=CITES)
    results = await judge_pass(judge, [case("q01")], {"q01": [partial]})
    assert results["q01"].correct is judge.correct
    assert results["q01"].faithful is judge.faithful
    assert judge.correctness_calls and judge.faithfulness_calls == [(partial.answer, ["引用原文"])]


async def test_a_refusal_that_still_cites_something_is_not_scored_as_a_rule_based_zero() -> None:
    judge = FakeJudge()
    cited_refusal = gen(NO_RESULT_TEXT, citations=CITES)
    await judge_pass(judge, [case("q01")], {"q01": [cited_refusal]})
    assert len(judge.correctness_calls) == 1


async def test_a_full_refusal_covers_none_of_the_key_points() -> None:
    results = await judge_pass(
        FakeJudge(), [case("q01", key_points=("一", "二", "三"))], {"q01": [gen(NO_RESULT_TEXT)]}
    )
    verdict = results["q01"].correct
    assert verdict is not None and verdict.score == 0
    assert verdict.detail == {"covered": [False, False, False]}


async def test_an_answer_without_citations_has_no_faithfulness_score() -> None:
    """用真实的 Judge：没有引用片段就无从核对，不调用裁判模型，也不计入忠实度。"""

    class Completer:
        def __init__(self) -> None:
            self.calls = 0

        async def complete(self, messages):
            self.calls += 1
            return '{"covered": [true, true], "contradiction": false, "correct": 1, "reason": "ok"}'

    completer = Completer()
    results = await judge_pass(Judge(completer), [case("q01")], {"q01": [gen("答案没有引用")]})
    assert results["q01"].faithful is not None and results["q01"].faithful.score is None
    assert results["q01"].correct is not None and results["q01"].correct.score == 1
    assert completer.calls == 1  # 只有正确率调用了裁判


# ------------------------------------------------------------------ 汇总


def outcome(chunks, doc_hits, evidence_hits, ms: float = 100.0) -> RetrievalOutcome:
    return RetrievalOutcome(chunks, ms, doc_hits, evidence_hits)


def llm_run(ttft: float, total: float, prompt: int, completion: int) -> Generation:
    return Generation(
        answer="答案",
        ttft_ms=ttft,
        total_ms=total,
        prompt_tokens=prompt,
        completion_tokens=completion,
    )


def scenario():
    cases = [case("q01", key_points=("一", "二", "三")), case("q02"), case("n01", answerable=False)]
    retrievals = {
        "q01": outcome(
            [rc("甲.pdf", "a", 0.8), rc("甲.pdf", "证据甲", 0.7)],
            [True, True],
            [False, True],
            ms=100,
        ),
        "q02": outcome([rc("乙.pdf", "b", 0.6)], [False], [False], ms=300),
        "n01": outcome([rc("甲.pdf", "c", 0.4)], [True], [False], ms=200),
    }
    generations = {
        "q01": [
            llm_run(1000, 4000, 1000, 100),
            llm_run(2000, 5000, 1200, 120),
            llm_run(3000, 6000, 1400, 140),
        ],
        "q02": [
            Generation(
                answer=NO_RESULT_TEXT, ttft_ms=1, total_ms=2, prompt_tokens=0, completion_tokens=0
            )
        ],  # fmt: skip
        "n01": [llm_run(9000, 9500, 900, 50)],
    }
    judged = {
        "q01": Judged(Verdict(1, ""), Verdict(1, "", {"covered": [True, True, False]})),
        "q02": Judged(None, Verdict(0, "拒答", {"covered": [False, False]})),
        "n01": Judged(refusal_ok=True),
    }
    return cases, retrievals, generations, judged


def test_summarize_config_computes_every_metric() -> None:
    cases, retrievals, generations, judged = scenario()
    s = summarize_config("clean_on", True, 96, cases, retrievals, generations, judged)
    assert (s["label"], s["clean_noise"], s["chunks"]) == ("clean_on", True, 96)
    # 检索指标只统计有答案的问题（q01 命中、q02 没命中）
    assert s["retrieval"] == {
        "recall5_doc": 0.5,
        "recall5_evidence": 0.5,
        "mrr_doc": 0.5,
        "mrr_evidence": 0.25,  # q01 的证据在第 2 位
    }
    assert s["answers"] == {
        "faithfulness": 1.0,
        "faithfulness_n": 1,
        "correctness": 0.5,
        "correctness_n": 2,
        # q01 三条要点覆盖了两条；q02 完全拒答，两条要点都没覆盖，同样进分母
        "coverage": pytest.approx(1 / 3),
        "coverage_n": 2,
        "refusal_ok": 1.0,
        "refusal_n": 1,
        "judge_failures": 0,
        "generation_failures": 0,
    }


def test_latency_and_tokens_only_count_real_model_runs_of_answerable_questions() -> None:
    cases, retrievals, generations, judged = scenario()
    s = summarize_config("c", True, 1, cases, retrievals, generations, judged)
    # 只有 q01 的 3 次：没有答案的问题（n01）和被直接拒答的（q02，没调用大模型）都不算
    assert s["latency"]["ttft_ms"] == {"p50": 2000, "p95": 3000, "n": 3}
    assert s["latency"]["total_ms"] == {"p50": 5000, "p95": 6000, "n": 3}
    # 检索耗时统计全部问题
    assert s["latency"]["retrieval_ms"] == {"p50": 200, "p95": 300, "n": 3}
    assert s["tokens"] == {"prompt_avg": 1200, "completion_avg": 120}


def test_per_question_rows() -> None:
    cases, retrievals, generations, judged = scenario()
    rows = {
        r["id"]: r
        for r in summarize_config("c", True, 1, cases, retrievals, generations, judged)[
            "per_question"
        ]
    }
    assert rows["q01"] == {
        "id": "q01",
        "answerable": True,
        "doc_hit5": True,
        "evidence_hit5": True,
        "rr_evidence": 0.5,
        "top1": 0.8,
        "key_score": 0.7,
        "faithful": 1,
        "correct": 1,
        "ttft_ms": 1000,
        "error": None,
    }
    assert rows["q02"]["doc_hit5"] is False and rows["q02"]["key_score"] is None
    assert rows["q02"]["faithful"] is None and rows["q02"]["correct"] == 0
    # 没有答案的问题：correct 列表示"拒答是否正确"
    assert rows["n01"]["answerable"] is False and rows["n01"]["correct"] == 1
    judged["n01"] = Judged(refusal_ok=False)
    again = summarize_config("c", True, 1, cases, retrievals, generations, judged)
    assert next(r for r in again["per_question"] if r["id"] == "n01")["correct"] == 0


def test_per_question_rows_contain_no_question_text_or_document_names() -> None:
    cases, retrievals, generations, judged = scenario()
    text = json.dumps(
        summarize_config("c", True, 1, cases, retrievals, generations, judged), ensure_ascii=False
    )
    for needle in ("问题-q01", "甲.pdf", "乙.pdf", "证据甲", "要点一"):
        assert needle not in text


def test_judge_and_generation_failures_are_counted() -> None:
    cases, retrievals, generations, judged = scenario()
    judged["q01"] = Judged(Verdict(None, "x"), Verdict(None, "y"))
    generations["n01"][0] = Generation(error="50002 模型调用失败")
    judged["n01"] = Judged()
    s = summarize_config("c", True, 1, cases, retrievals, generations, judged)
    assert s["answers"]["judge_failures"] == 2  # 两次评判失败
    assert s["answers"]["generation_failures"] == 1  # 一次生成失败，另外单列
    assert s["answers"]["faithfulness"] is None and s["answers"]["faithfulness_n"] == 0
    assert s["answers"]["correctness"] == 0.0 and s["answers"]["correctness_n"] == 1
    assert s["answers"]["refusal_ok"] is None and s["answers"]["refusal_n"] == 0
    row = next(r for r in s["per_question"] if r["id"] == "n01")
    assert row["error"] == "50002 模型调用失败" and row["correct"] is None


def test_failed_runs_do_not_count_towards_latency() -> None:
    cases, retrievals, generations, judged = scenario()
    generations["q01"].append(Generation(error="50002 模型调用失败", total_ms=99_999))
    s = summarize_config("c", True, 1, cases, retrievals, generations, judged)
    assert s["latency"]["total_ms"] == {"p50": 5000, "p95": 6000, "n": 3}
    assert s["latency"]["ttft_ms"]["n"] == 3


def test_a_run_without_a_first_token_counts_towards_total_time_but_not_first_token_time() -> None:
    cases, retrievals, generations, judged = scenario()
    generations["q01"].append(Generation(answer="答", ttft_ms=None, total_ms=7000))
    s = summarize_config("c", True, 1, cases, retrievals, generations, judged)
    assert s["latency"]["ttft_ms"] == {"p50": 2000, "p95": 3000, "n": 3}
    assert s["latency"]["total_ms"]["n"] == 4


def test_verdicts_of_unanswerable_questions_never_count_towards_faithfulness_or_correctness() -> (
    None
):
    cases, retrievals, generations, judged = scenario()
    judged["n01"] = Judged(Verdict(0, ""), Verdict(0, "", {"covered": [False]}), refusal_ok=True)
    s = summarize_config("c", True, 1, cases, retrievals, generations, judged)
    assert (s["answers"]["faithfulness"], s["answers"]["faithfulness_n"]) == (1.0, 1)
    assert (s["answers"]["correctness"], s["answers"]["correctness_n"]) == (0.5, 2)
    assert s["answers"]["coverage"] == pytest.approx(1 / 3)
    assert s["answers"]["coverage_n"] == 2


def test_per_question_separates_document_hits_from_evidence_hits_within_the_top_five() -> None:
    chunks = [rc("甲.pdf", "没有证据", 0.9 - i / 100, i) for i in range(6)]
    cases = [case("q01"), case("q02")]
    retrievals = {
        # 第 1 位文档对、证据没有；第 6 位才有证据（超出前 5）
        "q01": outcome(chunks, [True] * 6, [False] * 5 + [True]),
        "q02": outcome(chunks[:1], [True], [True]),
    }
    generations = {c.id: [Generation(answer="答")] for c in cases}
    s = summarize_config(
        "c", True, 1, cases, retrievals, generations, {c.id: Judged() for c in cases}
    )
    q1, q2 = s["per_question"]
    assert (q1["doc_hit5"], q1["evidence_hit5"]) == (True, False)
    assert q1["rr_evidence"] == pytest.approx(1 / 6)
    assert (q2["doc_hit5"], q2["evidence_hit5"]) == (True, True)
    assert s["retrieval"]["recall5_doc"] == 1.0 and s["retrieval"]["recall5_evidence"] == 0.5


def test_a_failed_generation_leaves_every_denominator_and_is_listed_on_its_own() -> None:
    cases, retrievals, generations, judged = scenario()
    generations["q01"] = [Generation(error="50002 模型调用失败")]
    judged["q01"] = Judged()
    s = summarize_config("c", True, 1, cases, retrievals, generations, judged)
    a = s["answers"]
    assert a["generation_failures"] == 1 and a["judge_failures"] == 0
    # q01 不在忠实度、正确率、覆盖率的分母里：只剩 q02（完全拒答，记 0）
    assert (a["faithfulness"], a["faithfulness_n"]) == (None, 0)
    assert (a["correctness"], a["correctness_n"]) == (0.0, 1)
    assert (a["coverage"], a["coverage_n"]) == (0.0, 1)


def test_an_error_after_a_partial_answer_is_a_generation_failure_too() -> None:
    cases, retrievals, generations, judged = scenario()
    generations["q01"] = [Generation(answer="说到一半", error="50002 模型调用失败")]
    judged["q01"] = Judged()
    s = summarize_config("c", True, 1, cases, retrievals, generations, judged)
    assert s["answers"]["generation_failures"] == 1


def test_coverage_only_counts_verdicts_that_say_which_points_were_covered() -> None:
    cases, retrievals, generations, judged = scenario()
    judged["q02"] = Judged(None, Verdict(1, "正确", {}))  # 评了分，但没有给出逐条覆盖情况
    a = summarize_config("c", True, 1, cases, retrievals, generations, judged)["answers"]
    assert a["correctness_n"] == 2 and a["coverage_n"] == 1


def test_an_empty_answer_without_an_error_is_a_generation_failure_too() -> None:
    cases, retrievals, generations, judged = scenario()
    generations["q01"] = [Generation(answer="  \n")]
    judged["q01"] = Judged()
    s = summarize_config("c", True, 1, cases, retrievals, generations, judged)
    assert s["answers"]["generation_failures"] == 1


def test_unknown_token_usage_is_left_out_of_the_average() -> None:
    cases, retrievals, generations, judged = scenario()
    generations["q01"][0] = Generation(answer="答", ttft_ms=1, total_ms=2)  # 用量未知
    s = summarize_config("c", True, 1, cases, retrievals, generations, judged)
    assert s["tokens"] == {"prompt_avg": 1300, "completion_avg": 130}


def test_threshold_summary_uses_the_best_chunk_and_recommends_the_highest_safe_threshold() -> None:
    cases = [case("q01"), case("q02"), case("n01", answerable=False)]
    retrievals = {
        "q01": outcome([rc("甲.pdf", "证据甲", 0.7)], [True], [True]),
        "q02": outcome(
            [rc("甲.pdf", "x", 0.9), rc("甲.pdf", "证据甲", 0.65)], [True, True], [False, True]
        ),
        "n01": outcome([rc("甲.pdf", "无关", 0.4)], [False], [False]),
    }
    rows, recommended = threshold_summary(cases, retrievals)
    by_t = {r["threshold"]: r for r in rows}
    assert recommended == 0.65  # 含证据的切片分数是 0.7 和 0.65
    assert by_t[0.65]["key_chunk_kept"] == 1.0
    assert by_t[0.675]["key_chunk_kept"] == 0.5
    assert by_t[0.4]["refusal_ok"] == 0.0 and by_t[0.425]["refusal_ok"] == 1.0
    assert by_t[0.8]["answerable_reach"] == 0.5  # 只有 q02 的最高分 0.9 达标


def test_threshold_summary_treats_no_results_as_a_zero_score_and_may_find_no_threshold() -> None:
    cases = [case("q01"), case("n01", answerable=False)]
    retrievals = {"q01": outcome([], [], []), "n01": outcome([], [], [])}
    rows, recommended = threshold_summary(cases, retrievals)
    assert recommended is None
    first = rows[0]
    assert first["answerable_reach"] == 0.0 and first["refusal_ok"] == 1.0


def test_threshold_summary_without_unanswerable_questions_has_no_refusal_figure() -> None:
    retrievals = {"q01": outcome([rc("甲.pdf", "证据甲", 0.7)], [True], [True])}
    rows, _ = threshold_summary([case("q01")], retrievals)
    assert all(r["refusal_ok"] is None for r in rows)


# ------------------------------------------------------------------ 本机的详细结果


def test_details_hold_the_full_story_for_manual_review() -> None:
    cases, retrievals, generations, judged = scenario()
    generations["q01"][0] = Generation(answer="答案[1]", citations=[
        {"index": 1, "docName": "甲.pdf", "pageNo": 3, "content": "引用原文"}
    ])  # fmt: skip
    rows = {r["id"]: r for r in details_for_review(cases, retrievals, generations, judged)}
    q1 = rows["q01"]
    assert q1["question"] == "问题-q01" and q1["key_points"] == ["一", "二", "三"]
    assert q1["answer"] == "答案[1]"
    assert q1["cited"] == [{"index": 1, "doc": "甲.pdf", "page": 3, "content": "引用原文"}]
    assert [(x["doc"], x["score"], x["evidence_hit"]) for x in q1["retrieved"]] == [
        ("甲.pdf", 0.8, False),
        ("甲.pdf", 0.7, True),
    ]
    assert q1["faithful"]["score"] == 1
    assert q1["correct"]["detail"] == {"covered": [True, True, False]}
    assert rows["n01"]["refusal_ok"] is True and rows["n01"]["faithful"] is None


def test_details_keep_only_the_top_five_retrieved_chunks() -> None:
    chunks = [rc("甲.pdf", f"c{i}", 0.9 - i / 100, i) for i in range(8)]
    retrievals = {"q01": outcome(chunks, [True] * 8, [False] * 8)}
    rows = details_for_review(
        [case("q01")], retrievals, {"q01": [Generation(answer="a")]}, {"q01": Judged()}
    )
    assert len(rows[0]["retrieved"]) == 5
    assert rows[0]["retrieved"][4]["score"] == pytest.approx(0.86)


def test_review_document_lists_answers_verdicts_and_reasons() -> None:
    cases, retrievals, generations, judged = scenario()
    judged["q01"] = Judged(Verdict(0, "第二条没有依据"), Verdict(1, "要点齐全"))
    generations["q01"][0] = Generation(answer="这是回答", error="50002 模型调用失败")
    details = {"clean_on": details_for_review(cases, retrievals, generations, judged)}
    text = render_review(details)
    assert "## clean_on" in text
    assert "### q01　问题-q01" in text
    assert "**回答**：这是回答　〔错误：50002 模型调用失败〕" in text
    assert "**参考要点**：要点一；要点二" in text
    assert "- 忠实度：0　第二条没有依据" in text
    assert "- 正确率：1　要点齐全" in text
    assert "- 拒答是否正确（规则判断）：True" in text  # n01
    assert "- 检索前 5：甲.pdf（0.800）；甲.pdf（0.700，含证据）" in text


def test_review_marks_an_empty_answer() -> None:
    cases = [case("q01")]
    retrievals = {"q01": outcome([], [], [])}
    details = details_for_review(cases, retrievals, {"q01": [Generation()]}, {"q01": Judged()})
    assert "**回答**：（空）" in render_review({"c": details})


# ------------------------------------------------------------------ 人工复核抽样


def review_details(n_questions: int = 12) -> dict[str, list[dict]]:
    """两个配置、每个配置 n_questions 道有答案的题加一道没有答案的题。"""

    def row(qid: str, answerable: bool) -> dict:
        return {
            "id": qid,
            "question": f"问题-{qid}",
            "key_points": ["要点"],
            "answer": f"回答-{qid}",
            "error": None,
            "retrieved": [],
            "cited": [{"index": 1, "doc": "甲.pdf", "page": 3, "content": f"引用-{qid}"}],
            "faithful": {"score": 1, "reason": "有依据"} if answerable else None,
            "correct": {"score": 1, "reason": "正确"} if answerable else None,
            "refusal_ok": None if answerable else True,
        }

    return {
        label: [row(f"q{i:02d}", True) for i in range(1, n_questions + 1)] + [row("n01", False)]
        for label in ("clean_on", "clean_off")
    }


def test_review_sample_has_ten_distinct_judged_answers() -> None:
    sample = pick_review_sample(review_details())
    assert len(sample) == 10 and len(set(sample)) == 10
    assert sample == sorted(sample)  # 稳定的顺序，复核稿按配置、题号排列
    assert all(qid.startswith("q") for _, qid in sample)  # 没有答案的问题不是裁判评的，不抽
    assert {label for label, _ in sample} <= {"clean_on", "clean_off"}


def test_review_sample_is_reproducible_but_depends_on_the_seed() -> None:
    details = review_details()
    assert pick_review_sample(details) == pick_review_sample(details)
    assert pick_review_sample(details, seed=1) != pick_review_sample(details, seed=2)


def test_review_sample_takes_everything_when_there_are_few_answers() -> None:
    details = review_details(n_questions=2)
    assert len(pick_review_sample(details)) == 4  # 两个配置 × 两道题
    assert pick_review_sample(details, size=3).__len__() == 3


def test_review_sample_counts_an_answer_with_only_one_verdict() -> None:
    details = review_details(n_questions=1)
    details["clean_on"][0]["faithful"] = None  # 没有引用，只有正确率
    assert ("clean_on", "q01") in pick_review_sample(details)
    details["clean_on"][0]["correct"] = None
    assert ("clean_on", "q01") not in pick_review_sample(details)


def test_a_sample_review_lists_only_the_chosen_answers_with_cited_text_and_boxes() -> None:
    details = review_details(n_questions=3)
    text = render_review(details, only=[("clean_on", "q02")], title="抽样", with_human_boxes=True)
    assert text.startswith("# 抽样（仅本机，不进仓库）")
    assert "### q02　问题-q02" in text and "### q01" not in text and "### n01" not in text
    assert "## clean_off" not in text
    assert "**引用 [1]**（甲.pdf，第 3 页）：\n\n引用-q02" in text
    assert text.count("**人工判断**") == 1


def test_the_full_review_has_no_human_boxes_and_lists_every_configuration() -> None:
    text = render_review(review_details(n_questions=1))
    assert "**人工判断**" not in text
    assert "## clean_on" in text and "## clean_off" in text and "### n01" in text


def test_a_citation_without_a_page_number_is_listed_without_one() -> None:
    details = review_details(n_questions=1)
    details["clean_on"][0]["cited"][0]["page"] = None
    assert "**引用 [1]**（甲.pdf）：" in render_review(details)


def test_write_results_adds_a_sample_for_the_human_check(tmp_path: Path) -> None:
    write_results(fake_result(), tmp_path / "out", None)
    sample = (tmp_path / "out" / "review-sample.md").read_text()
    assert "人工复核抽样（10 条）" in sample
    assert "**人工判断**" in sample
    # 假结果里只有 q01、q02 两道有答案的题
    assert "### q01" in sample and "### q02" in sample and "### n01" not in sample


# ------------------------------------------------------------------ 编排


async def test_evaluate_runs_every_config_against_its_own_knowledge_base() -> None:
    cases = [case("q01"), case("n01", answerable=False)]
    retriever = FakeRetriever(
        {
            "问题-q01": [rc("甲.pdf", "证据甲", 0.8)],
            "问题-n01": [rc("乙.pdf", "无关", 0.3)],
        }
    )
    chat = FakeChat(default=[TokenEvent("答案[1]"), CitationsEvent(CITES), DoneEvent(10, 5, 1)])
    judge = FakeJudge()
    looked_up: list[str] = []

    async def kb_lookup(name: str) -> tuple[int, int]:
        looked_up.append(name)
        return {"eval-clean": (11, 96), "eval-raw": (12, 114)}[name]

    progress: list[str] = []
    result = await evaluate(
        cases=cases,
        configs=[("clean_on", "eval-clean"), ("clean_off", "eval-raw")],
        clean_noise={"clean_on": True, "clean_off": False},
        retrieval=retriever,
        chat=chat,
        judge=judge,
        kb_lookup=kb_lookup,
        repeat=2,
        no_judge=False,
        progress=progress.append,
    )
    assert looked_up == ["eval-clean", "eval-raw"]
    assert [(c["label"], c["clean_noise"], c["chunks"]) for c in result["configs"]] == [
        ("clean_on", True, 96),
        ("clean_off", False, 114),
    ]
    assert [c[1] for c in retriever.calls] == [[11], [11], [12], [12]]
    assert sorted({c[1][0] for c in chat.calls}) == [11, 12]
    assert len(chat.calls) == 2 * 2 * 2  # 两个配置 × 两个问题 × 重复两次
    assert set(result["details"]) == {"clean_on", "clean_off"}
    assert result["threshold_config_label"] == "clean_on"  # 第一个配置用于校准阈值
    assert result["threshold_table"] and "threshold_recommendation" in result
    assert len(judge.correctness_calls) == 2  # 每个配置只有一个有答案的问题，各评判一次
    assert any("[clean_off] 评判" in line for line in progress)


async def test_a_label_without_a_noise_setting_is_reported_as_cleaned() -> None:
    async def kb_lookup(name: str) -> tuple[int, int]:
        return 1, 1

    result = await evaluate(
        cases=[case("q01")],
        configs=[("only", "kb")],
        clean_noise={},
        retrieval=FakeRetriever(),
        chat=FakeChat(default=[TokenEvent("a")]),
        judge=FakeJudge(),
        kb_lookup=kb_lookup,
        repeat=1,
        no_judge=False,
        progress=lambda _: None,
    )
    assert result["configs"][0]["clean_noise"] is True


async def test_no_judge_skips_the_judge_but_keeps_retrieval_and_latency() -> None:
    async def kb_lookup(name: str) -> tuple[int, int]:
        return 1, 5

    judge = FakeJudge()
    result = await evaluate(
        cases=[case("q01")],
        configs=[("c", "kb")],
        clean_noise={},
        retrieval=FakeRetriever({"问题-q01": [rc("甲.pdf", "证据甲", 0.8)]}),
        chat=FakeChat(default=[TokenEvent("答"), DoneEvent(1, 1, 0)]),
        judge=judge,
        kb_lookup=kb_lookup,
        repeat=1,
        no_judge=True,
        progress=lambda _: None,
    )
    assert judge.correctness_calls == [] and judge.faithfulness_calls == []
    config = result["configs"][0]
    assert config["retrieval"]["recall5_evidence"] == 1.0
    assert config["answers"]["correctness"] is None
    assert config["latency"]["ttft_ms"]["n"] == 1


async def test_a_missing_knowledge_base_stops_the_evaluation_before_any_model_call() -> None:
    async def kb_lookup(name: str) -> tuple[int, int]:
        raise KnowledgeBaseNotFound(f"找不到知识库：{name}")

    chat, retriever = FakeChat(), FakeRetriever()
    with pytest.raises(KnowledgeBaseNotFound):
        await evaluate(
            cases=[case("q01")],
            configs=[("c", "nope")],
            clean_noise={},
            retrieval=retriever,
            chat=chat,
            judge=FakeJudge(),
            kb_lookup=kb_lookup,
            repeat=1,
            no_judge=False,
            progress=lambda _: None,
        )
    assert retriever.calls == [] and chat.calls == []


# ------------------------------------------------------------------ 按名称找知识库


async def test_lookup_kb_returns_the_id_and_chunk_count(pool) -> None:
    seeded = await seed(pool, kb_name="eval-clean")
    for i in range(3):
        await add_chunk(
            pool, doc_id=seeded.doc_id, kb_id=seeded.kb_id, vector=vector_for(str(i)), index=i
        )
    other = await seed(pool, kb_name="eval-other", username="someone")
    await add_chunk(pool, doc_id=other.doc_id, kb_id=other.kb_id, vector=vector_for("x"))
    assert await lookup_kb(pool, "eval-clean") == (seeded.kb_id, 3)
    assert await lookup_kb(pool, "eval-other") == (other.kb_id, 1)


async def test_lookup_kb_rejects_unknown_and_deleted_knowledge_bases(pool) -> None:
    seeded = await seed(pool, kb_name="eval-gone")
    async with pool.connection() as conn:
        await conn.execute(
            "UPDATE knowledge_base SET deleted = true WHERE id = %s", (seeded.kb_id,)
        )
    for name in ("eval-gone", "never-existed"):
        with pytest.raises(KnowledgeBaseNotFound, match="找不到知识库"):
            await lookup_kb(pool, name)


# ------------------------------------------------------------------ 命令行


def test_parse_config() -> None:
    assert parse_config("clean_on=eval-clean") == ("clean_on", "eval-clean")
    assert parse_config(" a = b ") == ("a", "b")
    assert parse_config("a=b=c") == ("a", "b=c")
    for bad in ("nolabel", "=kb", "label=", "  =  "):
        with pytest.raises(argparse.ArgumentTypeError):
            parse_config(bad)


@pytest.mark.parametrize("bad", ["客户A=kb", "a b=kb", "a/b=kb", "x" * 33 + "=kb", "a.b=kb"])
def test_config_labels_reach_the_public_report_so_their_format_is_restricted(bad: str) -> None:
    with pytest.raises(argparse.ArgumentTypeError, match="标签只能含"):
        parse_config(bad)
    assert parse_config("x" * 32 + "=kb")[0] == "x" * 32
    assert parse_config("Clean-On_2=kb")[0] == "Clean-On_2"


def test_parse_clean_noise() -> None:
    assert parse_clean_noise("clean_on:on") == ("clean_on", True)
    assert parse_clean_noise("clean_off:off") == ("clean_off", False)
    for bad in ("clean_on", "clean_on:yes", ":on", "x:ON", "x:"):
        with pytest.raises(argparse.ArgumentTypeError):
            parse_clean_noise(bad)


def test_positive_int() -> None:
    assert positive_int("3") == 3
    for bad in ("0", "-1", "abc", "1.5", ""):
        with pytest.raises(argparse.ArgumentTypeError):
            positive_int(bad)


def test_parser_defaults_and_repeated_options(tmp_path: Path) -> None:
    args = build_parser().parse_args(
        [
            "--dataset", str(tmp_path / "d.jsonl"),
            "--config", "a=kb1",
            "--config", "b=kb2",
            "--clean-noise", "a:on",
            "--clean-noise", "b:off",
            "--out-dir", str(tmp_path / "out"),
        ]
    )  # fmt: skip
    assert args.config == [("a", "kb1"), ("b", "kb2")]
    assert args.clean_noise == [("a", True), ("b", False)]
    assert args.repeat == 3 and args.threshold is None and args.report is None
    assert args.database is None and args.no_judge is False


def test_parser_requires_dataset_config_and_out_dir(tmp_path: Path) -> None:
    parser = build_parser()
    with pytest.raises(SystemExit):
        parser.parse_args(["--config", "a=b", "--out-dir", str(tmp_path)])
    with pytest.raises(SystemExit):
        parser.parse_args(["--dataset", "d", "--out-dir", str(tmp_path)])
    with pytest.raises(SystemExit):
        parser.parse_args(["--dataset", "d", "--config", "a=b"])
    with pytest.raises(SystemExit):
        parser.parse_args(["--dataset", "d", "--config", "a=b", "--out-dir", "o", "--repeat", "0"])


# ------------------------------------------------------------------ 写结果


def fake_result() -> dict:
    cases, retrievals, generations, judged = scenario()
    config = summarize_config("clean_on", True, 96, cases, retrievals, generations, judged)
    rows, recommended = threshold_summary(cases, retrievals)
    summary = {
        "date": "2026-05-01",
        "settings": {
            "embedding_model": "m",
            "llm_model": "l",
            "judge_model": "l",
            "chunk_size": 800,
            "chunk_overlap": 100,
            "top_k": 5,
            "threshold": 0.3,
            "prompt_version": "qa-v2",
            "judge_version": "judge-v1",
            "thinking_enabled": False,
        },
        "dataset": {"answerable": 2, "unanswerable": 1, "documents": 2},
        "configs": [config],
        "threshold_table": rows,
        "threshold_recommendation": recommended,
        "threshold_config_label": "clean_on",
        "judge_tokens": {"calls": 3, "prompt": 100, "completion": 10},
    }
    details = {"clean_on": details_for_review(cases, retrievals, generations, judged)}
    return {"summary": summary, "details": details}


def test_write_results_creates_private_local_files_and_the_public_report(tmp_path: Path) -> None:
    out_dir, report = tmp_path / "results" / "run1", tmp_path / "docs" / "eval" / "r.md"
    write_results(fake_result(), out_dir, report)
    for name in ("summary.json", "details.json", "review.md", "review-sample.md"):
        path = out_dir / name
        assert path.exists()
        assert stat.S_IMODE(path.stat().st_mode) == 0o600  # 含问题和回答，只有本人可读
    assert json.loads((out_dir / "summary.json").read_text())["date"] == "2026-05-01"
    assert json.loads((out_dir / "details.json").read_text())["clean_on"][0]["id"] == "q01"
    assert "问题-q01" in (out_dir / "review.md").read_text()  # 本机的复核稿有问题原文
    text = report.read_text()
    assert text.startswith("# M1 冒烟评测报告")
    assert "问题-q01" not in text and "甲.pdf" not in text  # 公开的报告没有


def test_write_results_without_a_report_path_writes_no_report(tmp_path: Path) -> None:
    write_results(fake_result(), tmp_path / "out", None)
    assert sorted(p.name for p in tmp_path.rglob("*") if p.is_file()) == [
        "details.json",
        "review-sample.md",
        "review.md",
        "summary.json",
    ]


def test_main_writes_results_and_returns_zero(tmp_path: Path, monkeypatch) -> None:
    seen: list[argparse.Namespace] = []

    async def fake_run(args):
        seen.append(args)
        return fake_result()

    monkeypatch.setattr(run_eval, "_run", fake_run)
    code = main(
        ["--dataset", "d.jsonl", "--config", "a=kb", "--out-dir", str(tmp_path / "out"),
         "--report", str(tmp_path / "r.md"), "--repeat", "2"]
    )  # fmt: skip
    assert code == 0
    assert seen[0].repeat == 2 and seen[0].config == [("a", "kb")]
    assert (tmp_path / "out" / "summary.json").exists() and (tmp_path / "r.md").exists()


@pytest.mark.parametrize(
    "error", [DatasetError("第 3 行：缺少 id"), KnowledgeBaseNotFound("找不到知识库：x")]
)
def test_main_reports_expected_errors_without_a_traceback(
    tmp_path: Path, monkeypatch, capsys, error: Exception
) -> None:
    async def failing_run(args):
        raise error

    monkeypatch.setattr(run_eval, "_run", failing_run)
    code = main(["--dataset", "d.jsonl", "--config", "a=kb", "--out-dir", str(tmp_path / "out")])
    assert code == 2
    assert f"错误：{error}" in capsys.readouterr().err
    assert not (tmp_path / "out").exists()


def test_the_output_directory_may_not_be_inside_the_repository(
    tmp_path: Path, monkeypatch, capsys
) -> None:
    async def must_not_run(args):
        raise AssertionError("评测不应该开始：结果目录不合法")

    monkeypatch.setattr(run_eval, "_run", must_not_run)
    for inside in (REPO_ROOT, REPO_ROOT / "docs" / "eval", REPO_ROOT / "ai" / "new-dir"):
        code = main(["--dataset", "d.jsonl", "--config", "a=kb", "--out-dir", str(inside)])
        assert code == 2
        assert "--out-dir 不能在仓库里面" in capsys.readouterr().err
    assert not (REPO_ROOT / "ai" / "new-dir").exists()


def test_a_relative_output_directory_is_resolved_before_the_check(monkeypatch, capsys) -> None:
    async def must_not_run(args):
        raise AssertionError("评测不应该开始")

    monkeypatch.setattr(run_eval, "_run", must_not_run)
    monkeypatch.chdir(REPO_ROOT / "ai")
    assert main(["--dataset", "d", "--config", "a=kb", "--out-dir", "results"]) == 2
    assert main(["--dataset", "d", "--config", "a=kb", "--out-dir", "../results"]) == 2


def test_outside_directories_are_fine_even_when_the_name_starts_like_the_repository(
    tmp_path: Path,
) -> None:
    check_out_dir(tmp_path / "out")
    check_out_dir(REPO_ROOT.parent / (REPO_ROOT.name + "-results"))  # 同前缀的兄弟目录不是仓库


def test_main_lets_unexpected_errors_through(tmp_path: Path, monkeypatch) -> None:
    async def failing_run(args):
        raise RuntimeError("boom")

    monkeypatch.setattr(run_eval, "_run", failing_run)
    with pytest.raises(RuntimeError, match="boom"):
        main(["--dataset", "d.jsonl", "--config", "a=kb", "--out-dir", str(tmp_path / "out")])
