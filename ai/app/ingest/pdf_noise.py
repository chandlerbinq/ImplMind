"""PDF 噪声清洗：删除对检索没有价值、还会稀释向量的页面内容。

原因、规则和取舍见 docs/adr/0007-pdf-noise-cleaning.md。这里按位置和重复出现来判断，
不依赖任何具体的公司名或文档名，规则对别人的文档同样成立。

输入是每页的文字行（带纵向位置），输出是清洗后的同样结构；被整页删除的页面变成空列表，
页数不变，所以引用的页码仍然对应原 PDF 的页码。
"""

import re
from collections import Counter
from collections.abc import Callable
from dataclasses import dataclass, field, replace

from app.ingest.models import PageLine

# ---- 页码与页眉页脚 ----
PAGE_NUMBER_ZONE = 0.12  # 页面上下各 12% 内才可能是页码
MARGIN_ZONE = 0.14  # 页面上下各 14% 内才可能是页眉页脚
MIN_REPEAT_PAGES = 4  # 重复出现的页数至少这么多（页数很少的文档里，重复行更可能是内容）
REPEAT_PAGE_PERCENT = 30  # 且至少占总页数的这个百分比
MIN_MARGIN_KEY_CHARS = 2  # 太短的重复行（如 "}"）不当作页眉页脚

PAGE_NUMBER = re.compile(
    r"第\s*\d+\s*页(?:\s*[，,]?\s*共\s*\d+\s*页)?"
    r"|第\s*\d+\s*/\s*\d+\s*页"
    r"|[-—–]\s*\d+\s*[-—–]"
    r"|page\s+\d+(?:\s+of\s+\d+)?"
    r"|\d{1,4}(?:\s*/\s*\d{1,4})?",
    re.IGNORECASE,
)

# ---- 目录页 ----
LEADER = re.compile(r"\.{5,}|…{2,}|·{5,}")
TOC_MIN_LEADER_LINES = 6  # 带点线的行达到这个数，整页判为目录
TOC_MIN_LEADER_LINES_RATIO = 3  # 或至少 3 行，且占全页行数的 TOC_RATIO_PERCENT 以上（目录的续页）
TOC_RATIO_PERCENT = 30

# ---- 封面 ----
COVER_MIN_PAGES = 3
COVER_MAX_CHARS = 160
COVER_MAX_LINES = 14
COVER_WORDS = re.compile(
    r"版本|\bVer\b|Version|Release|手册|指南|Manual|Guide|\d{4}\s*年\s*\d{1,2}\s*月|\bv\d+(?:\.\d+)+",
    re.IGNORECASE,
)

# ---- 声明与联系方式 ----
LEGAL_FIRST_PAGES = 3
LEGAL_LAST_PAGES = 2
LEGAL_MIN_LINES = 3  # 页面上至少有这么多条关键词行，才认定那里有一块声明
LEGAL_MAX_GAP = 3  # 相邻两条关键词行之间最多隔这么多行，才算同一块声明
LEGAL_MAX_EXTENSION = 4  # 最后一条关键词行是被折行的句子时，最多再往下补几行
LEGAL_WRAPPED_MIN_CHARS = 24  # 比这短的行是"电话：…"这类独立短行，不会折到下一行
LEGAL = re.compile(
    r"声明|版权所有|版权信息|保留所有权利|商标|受版权法|©|Copyright|All rights reserved"
    r"|内部资料|禁止外传|电话[:：]|电子邮件|E-?mail|网址[:：]|传真|邮编",
    re.IGNORECASE,
)
SENTENCE_END = ("。", "！", "？", ".", "!", "?", "；", ";")

# ---- 图片文件名与符号行 ----
IMAGE_NAME = re.compile(r"[\w\-.()（）]+\.(?:png|jpe?g|gif|bmp|svg|webp|tiff?)", re.IGNORECASE)
# 只删项目符号和方框这类纯装饰的符号，以及连续的分隔线。PDF 会把表格逐格输出、
# 把 `key = value` 拆成三行，所以单独的 | = — 可能是正文的一部分，不动；
# 单个 "-" 或 "--verbose" 可能是命令行内容，也不动
SYMBOLS = set("·•●○■□◆▪")
DIVIDER = re.compile(r"-{3,}|={3,}|_{3,}|[—–─]{2,}")

# 控制字符（含 NUL）：PDF 里用自定义字体画的 ✓ ✗ 之类的符号，提取出来是 \x14 \x18 这样的乱码
CONTROL_CHARS = re.compile(r"[\x00-\x08\x0b-\x1f\x7f-\x9f]")

# 清洗后剩下的文字不到原来的一半，说明规则误判了：放弃清洗
MIN_KEPT_RATIO_PERCENT = 50


@dataclass
class CleanResult:
    pages: list[list[PageLine]]
    removed: Counter = field(default_factory=Counter)  # 类别 -> 删除的行数
    aborted: bool = False  # 清洗会删掉过多内容，已放弃，pages 是原样


def clean_pages(pages: list[list[PageLine]]) -> CleanResult:
    work = [list(page) for page in pages]
    removed: Counter = Counter()

    _strip_control_chars(work, removed)
    _remove_page_numbers(work, removed)
    _remove_repeated_margins(work, removed)
    _remove_toc_pages(work, removed)
    _remove_cover(work, removed)
    _remove_legal_blocks(work, removed)
    _remove_image_names(work, removed)
    _remove_symbol_lines(work, removed)

    before, after = _chars(pages), _chars(work)
    if before and after * 100 < before * MIN_KEPT_RATIO_PERCENT:
        return CleanResult([list(page) for page in pages], Counter(), aborted=True)
    return CleanResult(work, +removed)  # +removed 去掉计数为 0 的类别


def _chars(pages: list[list[PageLine]]) -> int:
    return sum(len(line.text) for page in pages for line in page)


def _drop(
    pages: list[list[PageLine]],
    removed: Counter,
    category: str,
    should_drop: Callable[[PageLine], bool],
) -> None:
    for i, page in enumerate(pages):
        kept = [line for line in page if not should_drop(line)]
        removed[category] += len(page) - len(kept)
        pages[i] = kept


def _strip_control_chars(pages: list[list[PageLine]], removed: Counter) -> None:
    for i, page in enumerate(pages):
        cleaned: list[PageLine] = []
        for line in page:
            text = CONTROL_CHARS.sub("", line.text.replace("\xa0", " ")).strip()
            if text != line.text:
                removed["控制字符"] += 1
            if text:
                cleaned.append(line if text == line.text else replace(line, text=text))
        pages[i] = cleaned


def _in_zone(line: PageLine, zone: float) -> bool:
    return line.y1 <= zone or line.y0 >= 1 - zone


# ---------------------------------------------------------------------------
# 页码、页眉页脚
# ---------------------------------------------------------------------------


def _remove_page_numbers(pages: list[list[PageLine]], removed: Counter) -> None:
    _drop(
        pages,
        removed,
        "页码",
        lambda line: (
            _in_zone(line, PAGE_NUMBER_ZONE) and bool(PAGE_NUMBER.fullmatch(line.text.strip()))
        ),
    )


def _normalize(text: str) -> str:
    """把数字统一成 #，让"第 3 章"和"第 4 章"、"第3/66页"和"第4/66页"得到同一个键。"""
    return re.sub(r"\d+", "#", re.sub(r"\s+", " ", text.strip()))


def _remove_repeated_margins(pages: list[list[PageLine]], removed: Counter) -> None:
    threshold = max(MIN_REPEAT_PAGES, -(-len(pages) * REPEAT_PAGE_PERCENT // 100))  # 向上取整
    seen_on: Counter = Counter()
    for page in pages:
        keys = {_normalize(line.text) for line in page if _in_zone(line, MARGIN_ZONE)}
        seen_on.update(
            k for k in keys if len(k.replace("#", "").replace(" ", "")) >= MIN_MARGIN_KEY_CHARS
        )
    repeated = {key for key, count in seen_on.items() if count >= threshold}
    if repeated:
        _drop(
            pages,
            removed,
            "页眉页脚",
            lambda line: _in_zone(line, MARGIN_ZONE) and _normalize(line.text) in repeated,
        )


# ---------------------------------------------------------------------------
# 目录页、封面
# ---------------------------------------------------------------------------


def _remove_toc_pages(pages: list[list[PageLine]], removed: Counter) -> None:
    for i, page in enumerate(pages):
        leaders = sum(1 for line in page if LEADER.search(line.text))
        is_toc = leaders >= TOC_MIN_LEADER_LINES or (
            leaders >= TOC_MIN_LEADER_LINES_RATIO and leaders * 100 >= len(page) * TOC_RATIO_PERCENT
        )
        if is_toc:
            removed["目录页"] += len(page)
            pages[i] = []


def _remove_cover(pages: list[list[PageLine]], removed: Counter) -> None:
    if len(pages) < COVER_MIN_PAGES or not pages[0]:
        return
    first = pages[0]
    text = "\n".join(line.text for line in first)
    if (
        len(text.replace("\n", "")) <= COVER_MAX_CHARS
        and len(first) <= COVER_MAX_LINES
        and COVER_WORDS.search(text)
    ):
        removed["封面"] += len(first)
        pages[0] = []


# ---------------------------------------------------------------------------
# 声明与联系方式
# ---------------------------------------------------------------------------


def _remove_legal_blocks(pages: list[list[PageLine]], removed: Counter) -> None:
    candidates = set(range(min(LEGAL_FIRST_PAGES, len(pages))))
    candidates |= set(range(max(0, len(pages) - LEGAL_LAST_PAGES), len(pages)))
    for i in sorted(candidates):
        spans = _legal_spans(pages[i])
        if not spans:
            continue
        drop = {j for start, end in spans for j in range(start, end + 1)}
        removed["声明"] += len(drop)
        pages[i] = [line for j, line in enumerate(pages[i]) if j not in drop]


def _legal_spans(lines: list[PageLine]) -> list[tuple[int, int]]:
    """找出页面上的声明块：相邻的关键词行成一簇，簇里至少要有 LEGAL_MIN_LINES 条才算。

    按簇而不是"第一条到最后一条"：页首偶然有一行夹杂着版权字样（例如页眉和小标题粘在一起），
    页尾才是真正的声明时，不能把两者之间的正文一起删掉。
    """
    hits = [i for i, line in enumerate(lines) if LEGAL.search(line.text)]
    clusters: list[list[int]] = []
    for i in hits:
        if clusters and i - clusters[-1][-1] - 1 <= LEGAL_MAX_GAP:
            clusters[-1].append(i)
        else:
            clusters.append([i])

    spans = []
    for cluster in clusters:
        if len(cluster) < LEGAL_MIN_LINES:
            continue
        start, end = cluster[0], cluster[-1]
        # 最后一条关键词行如果是一句被折行的话（较长、没有句末标点），把句子补完
        extended = 0
        while (
            end + 1 < len(lines) and extended < LEGAL_MAX_EXTENSION and _is_wrapped(lines[end].text)
        ):
            end += 1
            extended += 1
        spans.append((start, end))
    return spans


def _is_wrapped(text: str) -> bool:
    text = text.rstrip()
    return len(text) >= LEGAL_WRAPPED_MIN_CHARS and not text.endswith(SENTENCE_END)


# ---------------------------------------------------------------------------
# 图片文件名、符号行
# ---------------------------------------------------------------------------


def _remove_image_names(pages: list[list[PageLine]], removed: Counter) -> None:
    _drop(pages, removed, "图片文件名", lambda line: bool(IMAGE_NAME.fullmatch(line.text.strip())))


def _is_symbol_line(text: str) -> bool:
    compact = text.replace(" ", "").replace("\u3000", "")
    if not compact:
        return False
    return all(ch in SYMBOLS for ch in compact) or bool(DIVIDER.fullmatch(compact))


def _remove_symbol_lines(pages: list[list[PageLine]], removed: Counter) -> None:
    _drop(pages, removed, "符号行", lambda line: _is_symbol_line(line.text))
