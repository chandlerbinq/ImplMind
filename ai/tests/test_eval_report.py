import copy

import pytest

from eval.report import TARGETS, ms, num, pct, render_report


def question(qid: str, **overrides) -> dict:
    base = {
        "id": qid,
        "answerable": True,
        "doc_hit5": True,
        "evidence_hit5": True,
        "rr_evidence": 1.0,
        "top1": 0.7123,
        "key_score": 0.6543,
        "faithful": 1,
        "correct": 1,
        "ttft_ms": 1234.4,
        "error": None,
    }
    return {**base, **overrides}


def config(label: str = "clean_on", clean_noise: bool = True, **overrides) -> dict:
    base = {
        "label": label,
        "clean_noise": clean_noise,
        "chunks": 96,
        "retrieval": {
            "recall5_doc": 1.0,
            "recall5_evidence": 0.9167,
            "mrr_doc": 0.9,
            "mrr_evidence": 0.8123,
        },
        "answers": {
            "faithfulness": 0.9167,
            "correctness": 0.75,
            "coverage": 0.8333,
            "refusal_ok": 0.6667,
            "judge_failures": 2,
            "generation_failures": 1,
            "faithfulness_n": 12,
            "correctness_n": 12,
            "coverage_n": 11,
            "refusal_n": 3,
        },
        "latency": {
            "retrieval_ms": {"p50": 400.0, "p95": 900.0, "n": 15},
            "ttft_ms": {"p50": 1500.0, "p95": 2600.0, "n": 36},
            "total_ms": {"p50": 5000.0, "p95": 8000.0, "n": 36},
        },
        "tokens": {"prompt_avg": 1450.2, "completion_avg": 180.7},
        "per_question": [
            question("q01"),
            question("q02", doc_hit5=True, evidence_hit5=False, faithful=0, correct=0),
            question("q03", doc_hit5=False, evidence_hit5=False, faithful=None, correct=None),
            question(
                "n01",
                answerable=False,
                doc_hit5=False,
                evidence_hit5=False,
                key_score=None,
                faithful=None,
                correct=1,
                ttft_ms=None,
            ),
        ],
    }
    return {**base, **overrides}


def make_summary(**overrides) -> dict:
    base = {
        "date": "2026-05-01",
        "settings": {
            "embedding_model": "BAAI/bge-m3",
            "llm_model": "deepseek-v4-flash",
            "judge_model": "deepseek-v4-flash",
            "chunk_size": 800,
            "chunk_overlap": 100,
            "top_k": 5,
            "threshold": 0.3,
            "prompt_version": "qa-v2",
            "judge_version": "judge-v1",
            "thinking_enabled": False,
        },
        "dataset": {"answerable": 12, "unanswerable": 3, "documents": 5},
        "configs": [config(), config("clean_off", False, chunks=114)],
        "threshold_table": [
            {
                "threshold": 0.3,
                "answerable_reach": 1.0,
                "key_chunk_kept": 1.0,
                "refusal_ok": 0.0,
            },
            {
                "threshold": 0.5,
                "answerable_reach": 0.9167,
                "key_chunk_kept": 0.8333,
                "refusal_ok": None,
            },
        ],
        "threshold_recommendation": 0.45,
        "threshold_config_label": "clean_on",
        "judge_tokens": {"calls": 40, "prompt": 52000, "completion": 6000},
    }
    return {**base, **overrides}


# ------------------------------------------------------------------ 格式化


def test_formatters_show_a_dash_for_missing_values() -> None:
    assert pct(None) == num(None) == ms(None) == "—"


def test_formatters() -> None:
    assert pct(0.91667) == "91.7%"
    assert pct(1.0) == "100.0%"
    assert num(0.81234) == "0.812"
    assert num(1450.2, 0) == "1450"
    assert ms(1234.4) == "1,234 ms"


# ------------------------------------------------------------------ 内容


def test_report_has_title_settings_and_dataset_size() -> None:
    text = render_report(make_summary())
    assert text.startswith("# M1 冒烟评测报告（2026-05-01）")
    assert "`BAAI/bge-m3`" in text
    assert "Top-5" in text
    assert "切分 800 字、重叠 100 字" in text
    assert "`deepseek-v4-flash`" in text
    assert "提示词 `qa-v2`" in text
    assert "裁判提示词 `judge-v1`" in text
    assert "相关度阈值 0.3" in text
    assert "15 条（有答案 12，无答案 3），来自 5 份" in text
    assert "思考模式关" in text


def test_report_says_when_thinking_is_on() -> None:
    summary = make_summary()
    summary["settings"]["thinking_enabled"] = True
    assert "思考模式开" in render_report(summary)


def test_comparison_table_has_one_column_per_config_with_its_noise_switch() -> None:
    text = render_report(make_summary())
    assert "| 指标 | clean_on（清洗开） | clean_off（清洗关） |" in text
    assert "| 切片数 | 96 | 114 |" in text
    assert "| 裁判失败次数 | 2 | 2 |" in text
    assert "| 生成失败次数 | 1 | 1 |" in text


def test_metric_values_land_in_the_right_rows() -> None:
    cfg = config(
        retrieval={
            "recall5_doc": 0.9,
            "recall5_evidence": 0.8,
            "mrr_doc": 0.7,
            "mrr_evidence": 0.6,
        },
        answers={
            "faithfulness": 0.5,
            "correctness": 0.4,
            "coverage": 0.3,
            "refusal_ok": 0.2,
            "judge_failures": 0,
        },
    )
    text = render_report(make_summary(configs=[cfg]))
    rows = {line.split("|")[1].strip(): line for line in text.splitlines() if line.startswith("| ")}
    assert "90.0%" in rows["检索召回率@5（文档级，设计文档定义）"]
    assert "80.0%" in rows["检索召回率@5（证据级，更严格）"]
    assert "0.700" in rows["MRR（文档级）"]
    assert "0.600" in rows["MRR（证据级）"]
    assert "50.0%" in rows["忠实度"]
    assert "40.0%" in rows["答案正确率"]
    assert "30.0%" in rows["要点覆盖率"]
    assert "20.0%" in rows["无答案问题的拒答正确率"]


@pytest.mark.parametrize(
    ("recall", "mark"),
    [(0.85, "✅"), (0.8499, "❌"), (1.0, "✅"), (0.0, "❌")],
)
def test_recall_target_is_marked_at_its_boundary(recall: float, mark: str) -> None:
    cfg = config()
    cfg["retrieval"]["recall5_doc"] = recall
    text = render_report(make_summary(configs=[cfg]))
    row = next(line for line in text.splitlines() if line.startswith("| 检索召回率@5（文档级"))
    assert row.rstrip().endswith(mark + " |")
    assert TARGETS["recall5"] == 0.85


@pytest.mark.parametrize(
    ("value", "mark"),
    [(0.9, "✅"), (0.8999, "❌")],
)
def test_faithfulness_target_is_marked_at_its_boundary(value: float, mark: str) -> None:
    cfg = config()
    cfg["answers"]["faithfulness"] = value
    text = render_report(make_summary(configs=[cfg]))
    row = next(line for line in text.splitlines() if line.startswith("| 忠实度"))
    assert row.rstrip().endswith(mark + " |")
    assert TARGETS["faithfulness"] == 0.90


def test_a_missing_metric_gets_no_mark() -> None:
    cfg = config()
    cfg["answers"]["faithfulness"] = None
    text = render_report(make_summary(configs=[cfg]))
    row = next(line for line in text.splitlines() if line.startswith("| 忠实度"))
    assert row.rstrip().endswith("—（n=12） |")  # 没有数值，也就没有 ✅/❌


def test_latency_table_shows_percentiles_and_sample_counts() -> None:
    text = render_report(make_summary())
    rows = {line.split("|")[1].strip(): line for line in text.splitlines() if line.startswith("| ")}
    assert "2,600 ms" in rows["首 token P95（有答案的问题）"]
    assert "1,500 ms" in rows["首 token P50（有答案的问题）"]
    assert "900 ms" in rows["检索（向量化 + 查库）P95"]
    assert "8,000 ms" in rows["完整回答 P95"]
    assert "| 首 token 样本数 | 36 | 36 |" in text
    assert "P95 首 token < 2 秒" in text


def test_token_usage_section() -> None:
    text = render_report(make_summary())
    assert "clean_on：每次回答平均输入 1450 token，输出 181 token" in text
    assert "裁判：40 次调用，输入 52,000 token，输出 6,000 token" in text


def test_judge_line_is_omitted_when_the_judge_did_not_run() -> None:
    text = render_report(make_summary(judge_tokens=None))
    token_section = text.split("## Token 用量")[1].split("## 相关度")[0]
    assert "次调用" not in token_section
    assert "clean_on：每次回答平均输入" in token_section


def test_threshold_section() -> None:
    text = render_report(make_summary())
    assert "## 相关度阈值校准（基于 clean_on）" in text
    assert "| 0.300 | 100.0% | 100.0% | 0.0% |" in text
    assert "| 0.500 | 91.7% | 83.3% | — |" in text
    assert "最高的阈值是 **0.45**" in text


def test_threshold_section_when_no_threshold_is_good_enough() -> None:
    text = render_report(make_summary(threshold_recommendation=None))
    assert "没有任何阈值能让证据片段达标比例 ≥ 90%" in text
    assert "最高的阈值是" not in text


def test_per_question_rows() -> None:
    text = render_report(make_summary())
    # 有答案、全部命中
    assert "| q01 | 是 | ✔ | ✔ | 0.712 | 0.654 | ✔ | ✔ | 1,234 ms |" in text
    # 文档命中、证据没命中，忠实和正确都是 0
    assert "| q02 | 是 | ✔ | ✘ | 0.712 | 0.654 | ✘ | ✘ | 1,234 ms |" in text
    # 没有裁判结论
    assert "| q03 | 是 | ✘ | ✘ | 0.712 | 0.654 | — | — | 1,234 ms |" in text
    # 没有答案：命中列不适用；正确列表示"拒答是否正确"
    assert "| n01 | 否 | — | — | 0.712 | — | — | ✔ | — |" in text


def test_every_config_gets_its_own_per_question_table() -> None:
    text = render_report(make_summary())
    assert "### clean_on（清洗开）" in text
    assert "### clean_off（清洗关）" in text
    assert text.count("| q01 |") == 2


def test_single_config_report() -> None:
    text = render_report(make_summary(configs=[config()]))
    assert "| 指标 | clean_on（清洗开） |" in text
    assert "clean_off" not in text


# ------------------------------------------------------------------ 不泄露


SECRETS = ["SECRET-QUESTION", "SECRET-ANSWER", "SECRET-DOC.pdf", "SECRET-ERROR", "SECRET-SNIPPET"]


def test_only_whitelisted_fields_reach_the_report() -> None:
    """报告会提交到公开仓库。就算汇总里混进了问题、回答、文档名，渲染时也不能带出来。"""
    summary = make_summary()
    for cfg in summary["configs"]:
        for q in cfg["per_question"]:
            q.update(
                question="SECRET-QUESTION",
                answer="SECRET-ANSWER",
                doc_name="SECRET-DOC.pdf",
                error="SECRET-ERROR",
                snippet="SECRET-SNIPPET",
            )
    summary["dataset"]["sources"] = ["SECRET-DOC.pdf"]
    summary["details"] = {"clean_on": [{"question": "SECRET-QUESTION"}]}
    text = render_report(summary)
    for secret in SECRETS:
        assert secret not in text


def test_rendering_does_not_modify_its_input() -> None:
    summary = make_summary()
    before = copy.deepcopy(summary)
    render_report(summary)
    assert summary == before


def test_report_states_the_limits_of_the_evaluation() -> None:
    text = render_report(make_summary())
    assert "评测集和文档不在仓库里" in text
    assert "自己评自己" in text
    assert "抽样人工复核" in text


# ------------------------------------------------------------------ 缺项时的表现


def test_only_the_document_level_recall_carries_the_target_mark() -> None:
    """设计文档的目标针对文档级召回率；证据级是更严格的参考指标，不套用目标。"""
    text = render_report(make_summary())
    row = next(line for line in text.splitlines() if line.startswith("| 检索召回率@5（证据级"))
    assert "✅" not in row and "❌" not in row


def test_a_config_with_missing_sections_still_renders() -> None:
    bare = {"label": "bare", "clean_noise": False, "per_question": []}
    text = render_report(make_summary(configs=[bare]))
    assert "| 指标 | bare（清洗关） |" in text
    assert "| 切片数 | — |" in text
    assert "| 裁判失败次数 | 0 |" in text
    assert "| 首 token 样本数 | — |" in text
    assert "| 忠实度 | — |" in text


def test_the_threshold_section_names_the_first_config_when_no_label_is_given() -> None:
    summary = make_summary()
    del summary["threshold_config_label"]
    assert "## 相关度阈值校准（基于 clean_on）" in render_report(summary)


def test_a_recommended_threshold_of_zero_is_still_reported() -> None:
    text = render_report(make_summary(threshold_recommendation=0.0))
    assert "最高的阈值是 **0.0**" in text


def test_the_threshold_section_names_the_config_it_was_calibrated_on() -> None:
    text = render_report(make_summary(threshold_config_label="clean_off"))
    assert "## 相关度阈值校准（基于 clean_off）" in text


# ------------------------------------------------------------------ 样本数


def test_every_answer_metric_shows_the_number_of_answers_behind_it() -> None:
    cfg = config()
    cfg["answers"].update(faithfulness_n=11, correctness_n=12, coverage_n=10, refusal_n=3)
    text = render_report(make_summary(configs=[cfg]))
    rows = {line.split("|")[1].strip(): line for line in text.splitlines() if line.startswith("| ")}
    assert "（n=11）" in rows["忠实度"]
    assert "（n=12）" in rows["答案正确率"]
    assert "（n=10）" in rows["要点覆盖率"]
    assert "（n=3）" in rows["无答案问题的拒答正确率"]
    assert "n=" not in rows["检索召回率@5（文档级，设计文档定义）"]


def test_the_target_mark_still_comes_last_after_the_sample_size() -> None:
    cfg = config()
    cfg["answers"]["faithfulness"] = 0.95
    row = next(
        line for line in render_report(make_summary(configs=[cfg])).splitlines()
        if line.startswith("| 忠实度")
    )  # fmt: skip
    assert row.rstrip().endswith("（n=12） ✅ |")


def test_failures_are_listed_separately_for_the_judge_and_the_generation() -> None:
    cfg = config()
    cfg["answers"].update(judge_failures=3, generation_failures=5)
    text = render_report(make_summary(configs=[cfg]))
    assert "| 裁判失败次数 | 3 |" in text and "| 生成失败次数 | 5 |" in text


def test_a_sample_size_of_zero_is_shown_not_hidden() -> None:
    cfg = config()
    cfg["answers"].update(faithfulness=None, faithfulness_n=0)
    text = render_report(make_summary(configs=[cfg]))
    row = next(line for line in text.splitlines() if line.startswith("| 忠实度"))
    assert "—（n=0）" in row
