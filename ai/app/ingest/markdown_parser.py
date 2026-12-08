"""Markdown 解析：按标题层级切成带标题路径的文本块。"""

import re

from markdown_it import MarkdownIt
from markdown_it.token import Token

from app.ingest.models import Block, ParsedDocument, ParseError

# commonmark 加表格。不启用原始 HTML：HTML 标签对问答没有意义
_md = MarkdownIt("commonmark").enable("table")

_FRONT_MATTER = re.compile(r"\A---\s*\n.*?\n---\s*\n", re.DOTALL)


def parse_markdown(data: bytes, doc_name: str) -> ParsedDocument:
    try:
        text = data.decode("utf-8-sig")  # 兼容带 BOM 的 UTF-8
    except UnicodeDecodeError as exc:
        raise ParseError("Markdown 文件不是有效的 UTF-8 编码") from exc

    text = _FRONT_MATTER.sub("", text, count=1)  # YAML front matter 是元数据，不是正文
    tokens = _md.parse(text)

    blocks: list[Block] = []
    stack: list[tuple[int, str]] = []  # (标题层级, 标题文本)；只保存当前位置的祖先链
    has_heading = False

    def path() -> tuple[str, ...]:
        return (doc_name, *(title for _, title in stack))

    def emit(text_: str) -> None:
        if text_.strip():
            blocks.append(Block(text_.strip(), path()))

    i = 0
    while i < len(tokens):
        tok = tokens[i]
        if tok.type == "heading_open":
            level = int(tok.tag[1])
            title = _plain(tokens[i + 1]).strip()
            i += 3  # heading_open, inline, heading_close
            if title:
                has_heading = True
                while stack and stack[-1][0] >= level:  # 同级或更高级标题：弹出兄弟和子孙
                    stack.pop()
                stack.append((level, title))
        elif tok.type in ("fence", "code_block"):
            emit(tok.content)  # 代码块整体保留：部署文档里的命令和配置是核心内容
            i += 1
        elif tok.type == "paragraph_open":
            emit(_plain(tokens[i + 1]))
            i += 3
        elif tok.type == "table_open":
            end = _find_close(tokens, i, "table")
            emit(_table(tokens[i : end + 1]))
            i = end + 1
        elif tok.type in ("bullet_list_open", "ordered_list_open"):
            end = _find_close(tokens, i, tok.type.removesuffix("_open"))
            emit(_list(tokens[i : end + 1]))
            i = end + 1
        elif tok.type == "blockquote_open":
            end = _find_close(tokens, i, "blockquote")
            emit(_container_text(tokens[i + 1 : end]))
            i = end + 1
        else:
            i += 1  # hr、html_block 等对问答没有价值的块

    return ParsedDocument(blocks=_merge_adjacent(blocks), has_structure=has_heading)


def _plain(inline: Token) -> str:
    """行内内容的纯文本：保留代码和图片替代文字，去掉强调、链接等标记。"""
    if not inline.children:
        return inline.content
    parts: list[str] = []
    for child in inline.children:
        if child.type in ("text", "code_inline"):
            parts.append(child.content)
        elif child.type in ("softbreak", "hardbreak"):
            parts.append("\n")
        elif child.type == "image":
            parts.append(child.content)
    return "".join(parts)


def _find_close(tokens: list[Token], start: int, base: str) -> int:
    """找到与 tokens[start]（<base>_open）配对的 <base>_close，处理同类嵌套。"""
    depth = 0
    for j in range(start, len(tokens)):
        if tokens[j].type == f"{base}_open":
            depth += 1
        elif tokens[j].type == f"{base}_close":
            depth -= 1
            if depth == 0:
                return j
    return len(tokens) - 1  # 不会发生：markdown-it 保证 token 成对


def _table(tokens: list[Token]) -> str:
    """表格转成每行一条、单元格用 | 分隔的文本，保持行内容在同一行。"""
    rows: list[list[str]] = []
    for tok in tokens:
        if tok.type == "tr_open":
            rows.append([])
        elif tok.type == "inline" and rows:
            rows[-1].append(_plain(tok).strip())
    return "\n".join(" | ".join(row) for row in rows if any(row))


def _list(tokens: list[Token]) -> str:
    """列表转成缩进的 "- 项" 或 "1. 项"，嵌套按层级缩进。步骤类内容的编号会保留。"""
    lines: list[str] = []
    counters: list[int] = []  # 每层有序列表的当前序号
    kinds: list[str] = []  # 每层的类型
    for tok in tokens:
        if tok.type in ("bullet_list_open", "ordered_list_open"):
            kinds.append("ol" if tok.type == "ordered_list_open" else "ul")
            counters.append(int(tok.attrGet("start") or 1) - 1 if kinds[-1] == "ol" else 0)
        elif tok.type in ("bullet_list_close", "ordered_list_close"):
            kinds.pop()
            counters.pop()
        elif tok.type == "list_item_open":
            counters[-1] += 1
        elif tok.type == "inline":
            depth = len(kinds) - 1
            marker = f"{counters[-1]}." if kinds[-1] == "ol" else "-"
            lines.append("  " * depth + f"{marker} {_plain(tok)}")
    return "\n".join(lines)


def _container_text(tokens: list[Token]) -> str:
    return "\n".join(_plain(t) for t in tokens if t.type == "inline")


def _merge_adjacent(blocks: list[Block]) -> list[Block]:
    """同一标题路径下相邻的块合并：切分器按标题分段，段内再按长度切。"""
    merged: list[Block] = []
    for block in blocks:
        if merged and merged[-1].heading_path == block.heading_path:
            merged[-1] = Block(merged[-1].text + "\n\n" + block.text, block.heading_path)
        else:
            merged.append(block)
    return merged
