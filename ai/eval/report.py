"""把评测汇总渲染成 Markdown 报告（写入 docs/eval/，会提交到公开仓库）。

报告只含汇总数字和按编号（q01、n01）列出的逐题结果，不含文档名、问题、回答和原文片段：
评测用的文档来自真实项目，问题和回答也会透露文档内容。逐题的详细内容只写在本机的结果目录里。
"""

from collections.abc import Sequence

TARGETS = {"recall5": 0.85, "faithfulness": 0.90, "ttft_p95_ms": 2000}  # ARCHITECTURE.md 13.2


def pct(value: float | None) -> str:
    return "—" if value is None else f"{value * 100:.1f}%"


def num(value: float | None, digits: int = 3) -> str:
    return "—" if value is None else f"{value:.{digits}f}"


def ms(value: float | None) -> str:
    return "—" if value is None else f"{value:,.0f} ms"


def _mark(value: float | None, target: float, *, higher_is_better: bool = True) -> str:
    if value is None:
        return ""
    ok = value >= target if higher_is_better else value < target
    return " ✅" if ok else " ❌"


def _table(headers: Sequence[str], rows: Sequence[Sequence[str]]) -> str:
    lines = ["| " + " | ".join(headers) + " |", "|" + "|".join("---" for _ in headers) + "|"]
    lines += ["| " + " | ".join(row) + " |" for row in rows]
    return "\n".join(lines)


def _compare_table(configs: list[dict]) -> str:
    def cell(config: dict, group: str, key: str, fmt=pct, target=None, n_key=None) -> str:
        value = config.get(group, {}).get(key)
        text = fmt(value)
        n = config.get(group, {}).get(n_key) if n_key else None
        if n is not None:
            text += f"（n={n}）"
        return text + (_mark(value, target) if target is not None else "")

    def count(config: dict, key: str) -> str:
        return str(config.get("answers", {}).get(key, 0))

    rows = [
        ["切片数", *[str(c.get("chunks", "—")) for c in configs]],
        [
            "检索召回率@5（文档级，设计文档定义）",
            *[cell(c, "retrieval", "recall5_doc", target=TARGETS["recall5"]) for c in configs],
        ],
        [
            "检索召回率@5（证据级，更严格）",
            *[cell(c, "retrieval", "recall5_evidence") for c in configs],
        ],
        ["MRR（文档级）", *[cell(c, "retrieval", "mrr_doc", num) for c in configs]],
        ["MRR（证据级）", *[cell(c, "retrieval", "mrr_evidence", num) for c in configs]],
        [
            "忠实度",
            *[
                cell(
                    c,
                    "answers",
                    "faithfulness",
                    target=TARGETS["faithfulness"],
                    n_key="faithfulness_n",
                )
                for c in configs
            ],
        ],
        [
            "答案正确率",
            *[cell(c, "answers", "correctness", n_key="correctness_n") for c in configs],
        ],
        ["要点覆盖率", *[cell(c, "answers", "coverage", n_key="coverage_n") for c in configs]],
        [
            "无答案问题的拒答正确率",
            *[cell(c, "answers", "refusal_ok", n_key="refusal_n") for c in configs],
        ],
        ["裁判失败次数", *[count(c, "judge_failures") for c in configs]],
        ["生成失败次数", *[count(c, "generation_failures") for c in configs]],
    ]
    return _table(
        [
            "指标",
            *[f"{c['label']}（清洗{'开' if c.get('clean_noise') else '关'}）" for c in configs],
        ],
        rows,
    )


def _latency_table(configs: list[dict]) -> str:
    def row(name: str, key: str, stat: str) -> list[str]:
        return [name, *[ms(c.get("latency", {}).get(key, {}).get(stat)) for c in configs]]

    rows = [
        row("检索（向量化 + 查库）P50", "retrieval_ms", "p50"),
        row("检索（向量化 + 查库）P95", "retrieval_ms", "p95"),
        row("首 token P50（有答案的问题）", "ttft_ms", "p50"),
        row("首 token P95（有答案的问题）", "ttft_ms", "p95"),
        row("完整回答 P50", "total_ms", "p50"),
        row("完整回答 P95", "total_ms", "p95"),
        [
            "首 token 样本数",
            *[str(c.get("latency", {}).get("ttft_ms", {}).get("n", "—")) for c in configs],
        ],
    ]
    return _table(["耗时", *[c["label"] for c in configs]], rows)


def _threshold_table(rows: list[dict]) -> str:
    return _table(
        ["阈值", "有答案：最高分达标", "有答案：证据片段达标", "无答案：被直接拒答"],
        [
            [
                num(r["threshold"], 3),
                pct(r["answerable_reach"]),
                pct(r["key_chunk_kept"]),
                pct(r.get("refusal_ok")),
            ]
            for r in rows
        ],
    )


def _per_question(config: dict) -> str:
    rows = []
    for q in config.get("per_question", []):
        rows.append(
            [
                q["id"],
                "是" if q.get("answerable") else "否",
                "✔" if q.get("doc_hit5") else ("—" if not q.get("answerable") else "✘"),
                "✔" if q.get("evidence_hit5") else ("—" if not q.get("answerable") else "✘"),
                num(q.get("top1"), 3),
                num(q.get("key_score"), 3),
                {1: "✔", 0: "✘", None: "—"}[q.get("faithful")],
                {1: "✔", 0: "✘", None: "—"}[q.get("correct")],
                ms(q.get("ttft_ms")),
            ]
        )
    return _table(
        [
            "编号",
            "有答案",
            "文档命中@5",
            "证据命中@5",
            "最高分",
            "证据片段分",
            "忠实",
            "正确",
            "首 token",
        ],
        rows,
    )


def render_report(summary: dict) -> str:
    s = summary["settings"]
    d = summary["dataset"]
    configs = summary["configs"]
    primary = configs[0]
    out: list[str] = [f"# M1 冒烟评测报告（{summary['date']}）", ""]

    total = d["answerable"] + d["unanswerable"]
    thinking = "开" if s.get("thinking_enabled") else "关"
    out += [
        "## 评测设置",
        "",
        f"- 检索：向量检索 Top-{s['top_k']}（`{s['embedding_model']}`，HNSW），"
        f"切分 {s['chunk_size']} 字、重叠 {s['chunk_overlap']} 字",
        f"- 生成：`{s['llm_model']}`，提示词 `{s['prompt_version']}`，思考模式{thinking}，"
        f"相关度阈值 {s['threshold']}",
        f'- 裁判：`{s["judge_model"]}`（与生成是同一个模型，存在"自己评自己"的偏差），'
        f"裁判提示词 `{s['judge_version']}`",
        f"- 评测集：{total} 条（有答案 {d['answerable']}，无答案 {d['unanswerable']}），"
        f"来自 {d['documents']} 份真实实施文档（脱敏后）",
        "- 评测集和文档不在仓库里（来自真实项目）；本报告只含汇总数字和按编号的逐题结果",
        "",
        "## 结果对比：PDF 噪声清洗开 / 关",
        "",
        _compare_table(configs),
        "",
        "## 耗时",
        "",
        _latency_table(configs),
        "",
        f"目标：P95 首 token < {TARGETS['ttft_p95_ms'] / 1000:g} 秒（13.2）。"
        "首 token 时间从收到问题算起，含向量化、查库、大模型首个正文片段。",
        "",
    ]

    tokens = []
    for c in configs:
        t = c.get("tokens", {})
        tokens.append(
            f"- {c['label']}：每次回答平均输入 {num(t.get('prompt_avg'), 0)} token，"
            f"输出 {num(t.get('completion_avg'), 0)} token"
        )
    judge = summary.get("judge_tokens")
    out += ["## Token 用量", "", *tokens]
    if judge:
        out.append(
            f"- 裁判：{judge['calls']} 次调用，输入 {judge['prompt']:,} token，"
            f"输出 {judge['completion']:,} token"
        )
    out.append("")

    out += [
        f"## 相关度阈值校准（基于 {summary.get('threshold_config_label', primary['label'])}）",
        "",
        _threshold_table(summary["threshold_table"]),
        "",
    ]
    recommended = summary.get("threshold_recommendation")
    out.append(
        f'在"证据片段达标比例 ≥ 90%"的前提下，最高的阈值是 **{recommended}**。'
        if recommended is not None
        else "没有任何阈值能让证据片段达标比例 ≥ 90%。"
    )
    out += ["", "## 逐题结果（只列编号，内容见本机的结果目录）", ""]
    for config in configs:
        out += [
            f"### {config['label']}（清洗{'开' if config.get('clean_noise') else '关'}）",
            "",
            _per_question(config),
            "",
        ]

    out += [
        "## 说明与局限",
        "",
        "- 评测集很小（十几条），一个问题就是 6–8 个百分点；样本少时 P95 接近最大值。"
        "结论只用于对比方向，不是对外的指标。",
        "- 文档只有文字层：截图里的内容无法检索，评测问题都避开了。"
        "PDF 提取的命令常丢失空格，表格被拆成逐格输出。",
        "- 忠实度只核对引用片段；回答没有任何引用（比如拒答）时不参与忠实度统计。",
        "- 裁判模型与回答模型相同。按设计文档 12.2，裁判结果需要抽样人工复核。",
        "",
    ]
    return "\n".join(out)
