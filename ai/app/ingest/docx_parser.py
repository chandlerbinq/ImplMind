"""Word（.docx）解析：按标题样式切成带标题路径的文本块，表格按行转成文本。"""

import io
import re
import zipfile

from docx import Document
from docx.document import Document as DocxDocument
from docx.oxml.ns import qn
from docx.table import Table
from docx.text.paragraph import Paragraph

from app.ingest.models import Block, ParsedDocument, ParseError

# 样式名：英文模板是 "Heading 1"，中文模板是 "标题 1"；"Title"/"标题" 是文档标题（最高一级）
_HEADING = re.compile(r"^(?:heading|标题)\s*(\d+)$", re.IGNORECASE)
_TITLE_STYLES = {"title", "标题"}

# 解压后总大小的上限。.docx 本质是 zip，恶意构造的压缩包可以很小、解压后极大（zip bomb）
_MAX_UNCOMPRESSED_BYTES = 200 * 1024 * 1024


def parse_docx(data: bytes, doc_name: str) -> ParsedDocument:
    _check_zip(data)
    try:
        document = Document(io.BytesIO(data))
    except Exception as exc:  # noqa: BLE001  python-docx 对损坏文件抛出的异常类型很杂
        raise ParseError("Word 文件无法打开，可能已损坏或不是 .docx 格式") from exc

    blocks: list[Block] = []
    stack: list[tuple[int, str]] = []
    has_heading = False

    def path() -> tuple[str, ...]:
        return (doc_name, *(title for _, title in stack))

    for kind, item in _iter_body(document):
        if kind == "paragraph":
            text = item.text.strip()
            if not text:
                continue
            level = _heading_level(item)
            if level is not None:
                has_heading = True
                while stack and stack[-1][0] >= level:
                    stack.pop()
                stack.append((level, text))
            else:
                blocks.append(Block(_with_list_marker(item, text), path()))
        else:
            table_text = _table_text(item)
            if table_text:
                blocks.append(Block(table_text, path()))

    return ParsedDocument(blocks=_merge_adjacent(blocks), has_structure=has_heading)


def _check_zip(data: bytes) -> None:
    try:
        with zipfile.ZipFile(io.BytesIO(data)) as zf:
            total = sum(info.file_size for info in zf.infolist())
    except zipfile.BadZipFile as exc:
        raise ParseError("Word 文件无法打开，可能已损坏或不是 .docx 格式") from exc
    if total > _MAX_UNCOMPRESSED_BYTES:
        raise ParseError("Word 文件解压后过大，已拒绝处理")


def _iter_body(document: DocxDocument):
    """按文档中的原始顺序产出段落和表格。

    document.paragraphs 不含表格，如果只遍历它，Word 里的配置参数表会整个丢失。
    """
    for child in document.element.body.iterchildren():
        if child.tag == qn("w:p"):
            yield "paragraph", Paragraph(child, document)
        elif child.tag == qn("w:tbl"):
            yield "table", Table(child, document)


def _heading_level(paragraph: Paragraph) -> int | None:
    name = (paragraph.style.name if paragraph.style is not None else "").strip().lower()
    if name in _TITLE_STYLES:
        return 0  # 文档标题：比一级标题还高，使其他标题成为它的子级
    match = _HEADING.match(name)
    return int(match.group(1)) if match else None


def _with_list_marker(paragraph: Paragraph, text: str) -> str:
    # 列表段落在 Word 里靠样式或编号属性表示，纯文本里没有标记；补上 "- " 让列表在文本中仍可辨认
    style = (paragraph.style.name if paragraph.style is not None else "").lower()
    if "list" in style or "列表" in style:
        return f"- {text}"
    return text


def _table_text(table: Table) -> str:
    """表格转成每行一条、单元格用 | 分隔的文本。合并单元格只保留一次，避免重复内容。"""
    lines: list[str] = []
    for row in table.rows:
        cells: list[str] = []
        seen: set[int] = set()
        for cell in row.cells:
            if id(cell._tc) in seen:  # 横向合并的单元格会重复出现在 row.cells 里
                continue
            seen.add(id(cell._tc))
            cells.append(" ".join(cell.text.split()))
        if any(cells):
            lines.append(" | ".join(cells))
    return "\n".join(lines)


def _merge_adjacent(blocks: list[Block]) -> list[Block]:
    merged: list[Block] = []
    for block in blocks:
        if merged and merged[-1].heading_path == block.heading_path:
            # 连续的列表项之间只换一行，保持它们读起来是一组；其余块之间空一行
            both_list = merged[-1].text.splitlines()[-1].startswith("- ") and block.text.startswith(
                "- "
            )
            sep = "\n" if both_list else "\n\n"
            merged[-1] = Block(merged[-1].text + sep + block.text, block.heading_path)
        else:
            merged.append(block)
    return merged
