"""PDF 解析：优先用书签（目录）作为标题；没有书签时按字号保守推断；仍不可靠就按页降级。

本期不支持扫描件（ARCHITECTURE.md 第 1.4、15 节）：提取不到文字时明确报错，而不是入库一份空文档。
"""

import logging
from collections import Counter

import pymupdf

from app.ingest.models import Block, PageLine, ParsedDocument, ParseError
from app.ingest.pdf_noise import clean_pages

logger = logging.getLogger(__name__)

# 页数上限：避免超大 PDF 耗尽 Worker 内存（容器限制 768MB）。100 页 PDF 是验收场景（13.2）
MAX_PAGES = 2000

# 整份文档提取到的字符数低于此值，视为扫描件或无文字内容
MIN_TOTAL_CHARS = 20

# 字号推断标题的参数。宁可识别不出降级，也不要把正文误判为标题而污染检索
HEADING_SIZE_RATIO = 1.15  # 字号至少是正文字号的这么多倍
HEADING_MAX_CHARS = 60  # 标题行不会很长
MAX_HEADING_LINE_RATIO = 0.25  # 被判为标题的行占全部行的比例超过这个值，说明推断不可靠


def parse_pdf(data: bytes, doc_name: str, *, clean_noise: bool = True) -> ParsedDocument:
    try:
        pdf = pymupdf.open(stream=data, filetype="pdf")
    except Exception as exc:  # noqa: BLE001  PyMuPDF 对损坏文件的异常类型很杂
        raise ParseError("PDF 文件无法打开，可能已损坏") from exc

    with pdf:
        if pdf.needs_pass:
            raise ParseError("PDF 文件已加密，请先去除密码保护后再上传")
        if pdf.page_count == 0:
            raise ParseError("PDF 文件没有任何页面")
        if pdf.page_count > MAX_PAGES:
            raise ParseError(f"PDF 页数过多（{pdf.page_count} 页，上限 {MAX_PAGES} 页）")

        pages = [_extract_page(pdf[i]) for i in range(pdf.page_count)]
        total_chars = sum(len(line.text) for page in pages for line in page)
        if total_chars < MIN_TOTAL_CHARS:
            raise ParseError("PDF 中提取不到文字，可能是扫描件（暂不支持），请上传可复制文字的版本")
        if clean_noise:
            # 在判断"是不是扫描件"之后、识别标题之前清洗：页眉、目录、封面不应影响标题推断
            pages = _clean(pages)

        toc = [
            entry
            for entry in pdf.get_toc(simple=True)
            if _is_valid_toc_entry(entry, pdf.page_count)
        ]

    if toc:
        return ParsedDocument(blocks=_blocks_from_toc(pages, toc, doc_name), has_structure=True)

    inferred = _infer_headings(pages)
    if inferred is not None:
        return ParsedDocument(
            blocks=_blocks_from_lines(pages, inferred, doc_name), has_structure=True
        )

    # 降级：每页一块，路径只有文档名；page_no 始终记录（7.2）
    blocks = [
        Block("\n".join(line.text for line in page), (doc_name,), page_no=i + 1)
        for i, page in enumerate(pages)
        if page
    ]
    return ParsedDocument(blocks=blocks, has_structure=False)


# ---------------------------------------------------------------------------
# 页面提取
# ---------------------------------------------------------------------------


def _clean(pages: list[list[PageLine]]) -> list[list[PageLine]]:
    result = clean_pages(pages)
    if result.aborted:
        logger.warning("PDF 噪声清洗会删除过半的文字，疑似规则误判，已放弃清洗")
    elif result.removed:
        # 只记录各类噪声删了多少行，不记录内容
        logger.info("PDF 噪声清洗：%s", dict(result.removed))
    return result.pages


def _extract_page(page: pymupdf.Page) -> list[PageLine]:
    """按阅读顺序提取一页的文字行，每行带它最大的字号和纵向位置。"""
    height = page.rect.height or 1.0
    lines: list[PageLine] = []
    for block in page.get_text("dict", sort=True)["blocks"]:
        if block.get("type") != 0:  # 0 = 文本块；图片块忽略（本期不做图片内容理解）
            continue
        for line in block["lines"]:
            spans = [s for s in line["spans"] if s["text"].strip()]
            if not spans:
                continue
            text = "".join(s["text"] for s in spans).strip()
            _, top, _, bottom = line["bbox"]
            lines.append(
                PageLine(text, max(s["size"] for s in spans), top / height, bottom / height)
            )
    return lines


def _is_valid_toc_entry(entry: list, page_count: int) -> bool:
    level, title, page = entry[0], entry[1], entry[2]
    # 书签可能指向不存在的页（-1 表示无目标）或标题为空，这类条目没有用
    return level >= 1 and bool(str(title).strip()) and 1 <= page <= page_count


# ---------------------------------------------------------------------------
# 方式一：书签
# ---------------------------------------------------------------------------


def _blocks_from_toc(pages: list[list[PageLine]], toc: list[list], doc_name: str) -> list[Block]:
    """每个书签管辖从它所在页到下一个书签之前的页面；每页产出一个块，块不跨页。

    块不跨页是为了让引用的页码准确：如果把一个跨多页的章节合并成一个块，之后切出的 chunk 会全部
    标成起始页。同一标题下相邻的小块由切分器重新打包。

    限制：书签只精确到页。同一页内出现多个书签时，该页全部内容归属于其中最后一个（最深的）书签。
    """
    # 先把每个书签展开成它的标题路径
    paths: list[tuple[int, tuple[str, ...]]] = []  # (起始页, 路径)
    stack: list[tuple[int, str]] = []
    for level, title, page in ((e[0], str(e[1]).strip(), e[2]) for e in toc):
        while stack and stack[-1][0] >= level:
            stack.pop()
        stack.append((level, title))
        paths.append((page, (doc_name, *(t for _, t in stack))))

    blocks: list[Block] = []
    for page_index, page in enumerate(pages):
        if not page:
            continue
        page_no = page_index + 1
        # 取起始页 <= 当前页的最后一个书签的路径；同一页有多个书签时取最后一个（最具体）
        owner = (doc_name,)
        for start_page, path in paths:
            if start_page <= page_no:
                owner = path
            else:
                break
        text = "\n".join(line.text for line in page)
        # 页首若就是书签标题本身，去掉它（标题已经在路径里，不重复作为正文）
        blocks.append(Block(_strip_leading_title(text, owner), owner, page_no=page_no))
    return blocks


def _strip_leading_title(text: str, path: tuple[str, ...]) -> str:
    title = path[-1]
    first, _, rest = text.partition("\n")
    return rest if first.strip() == title and rest.strip() else text


# ---------------------------------------------------------------------------
# 方式二：字号推断
# ---------------------------------------------------------------------------


def _infer_headings(pages: list[list[PageLine]]) -> set[tuple[int, int]] | None:
    """返回被判为标题的 (页索引, 行索引) 集合；推断不可靠时返回 None。"""
    all_lines = [line for page in pages for line in page]
    if not all_lines:
        return None

    # 正文字号 = 按字符数加权出现最多的字号（正文占绝大多数字符）
    weight: Counter[float] = Counter()
    for line in all_lines:
        weight[round(line.size, 1)] += len(line.text)
    body_size = weight.most_common(1)[0][0]

    heading_sizes = sorted(
        {
            round(line.size, 1)
            for line in all_lines
            if line.size >= body_size * HEADING_SIZE_RATIO and len(line.text) <= HEADING_MAX_CHARS
        },
        reverse=True,
    )
    if not heading_sizes:
        return None

    headings = {
        (p, i)
        for p, page in enumerate(pages)
        for i, line in enumerate(page)
        if round(line.size, 1) in heading_sizes and len(line.text) <= HEADING_MAX_CHARS
    }
    # 行数太多被判为标题：说明字号差异来自排版（如整页大字号），不是标题层级
    if len(headings) > len(all_lines) * MAX_HEADING_LINE_RATIO:
        logger.info("字号推断出的标题过多（%d/%d 行），放弃并降级", len(headings), len(all_lines))
        return None
    return headings


def _blocks_from_lines(
    pages: list[list[PageLine]], headings: set[tuple[int, int]], doc_name: str
) -> list[Block]:
    sizes = sorted({round(pages[p][i].size, 1) for p, i in headings}, reverse=True)  # 越大层级越高
    level_of = {size: rank + 1 for rank, size in enumerate(sizes)}

    blocks: list[Block] = []
    stack: list[tuple[int, str]] = []
    buffer: list[str] = []
    buffer_page: int | None = None

    def path() -> tuple[str, ...]:
        return (doc_name, *(t for _, t in stack))

    def flush() -> None:
        nonlocal buffer, buffer_page
        text = "\n".join(buffer).strip()
        if text:
            blocks.append(Block(text, path(), page_no=buffer_page))
        buffer, buffer_page = [], None

    for p, page in enumerate(pages):
        # 翻页时结束上一块：块不跨页（原因见 _blocks_from_toc）。标题栈保留，新页内容仍属同一标题
        flush()
        for i, line in enumerate(page):
            if (p, i) in headings:
                flush()
                level = level_of[round(line.size, 1)]
                while stack and stack[-1][0] >= level:
                    stack.pop()
                stack.append((level, line.text))
            else:
                if buffer_page is None:
                    buffer_page = p + 1
                buffer.append(line.text)
    flush()
    return blocks
