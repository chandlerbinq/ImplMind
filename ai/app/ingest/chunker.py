"""切分：把解析出的文本块切成适合向量化和检索的 chunk（ARCHITECTURE.md 7.2）。

规则：
- 先按标题结构分段（解析器已经做完），每个段落带完整的标题路径；
- 段落正文超过 chunk_size 时按句子边界切分，相邻块重叠不超过 chunk_overlap；
- 单个句子本身超过 chunk_size（如没有标点的长行）时按字符硬切，硬切的相邻片段重叠 chunk_overlap；
- 每个 chunk 开头拼接标题路径，如 "部署手册 > 3. 安装 > 3.2 数据库配置"；
- 同一标题下相邻的小块（如 PDF 的相邻短页）在不超过 chunk_size 时合并，避免产生碎片。

chunk_size 约束的是**正文**长度，不含拼接的标题路径：路径深度不同不应挤占正文的预算。
输出是确定的：同一份输入永远得到相同的 chunk 序列，reindex 才是幂等的（5.6）。
"""

import re
from dataclasses import dataclass

from app.ingest.models import Block

PATH_SEPARATOR = " > "

# 句子结束符。ASCII 的 .!?; 只有后面是空白或行尾时才算结束，
# 避免切开 "3.2"、"v1.5"、"application.yml"
_CJK_END = "。！？；"
_ASCII_END = ".!?;"
_CLOSERS = "”’」』）)】\"'"  # 紧跟在结束符后面、应当留在本句里的收尾符号

# 硬切时优先在这些位置断开（只在窗口末尾 30% 内找），找不到就直接按长度切
_SOFT_BREAKS = "，,、；;：: \t"
_SOFT_BREAK_WINDOW = 0.3

# PostgreSQL 的文本类型不能包含 NUL（0x00），PDF 提取时偶尔会带出来；其他控制字符对检索也没有意义
_CONTROL_CHARS = re.compile(r"[\x00-\x08\x0b\x0c\x0e-\x1f\x7f]")


@dataclass(frozen=True)
class Chunk:
    chunk_index: int  # 在整份文档内从 0 开始连续编号（chunk 表的 (doc_id, chunk_index) 唯一）
    content: str  # 标题路径 + 换行 + 正文，用于向量化，也是引用里展示的全文
    heading_path: str  # " > " 连接的标题路径，对应 chunk.heading_path 列
    page_no: int | None
    char_count: int  # len(content)


def chunk_blocks(
    blocks: list[Block], *, chunk_size: int = 600, chunk_overlap: int = 100
) -> list[Chunk]:
    if chunk_size < 50:
        raise ValueError("chunk_size 过小（至少 50）")
    if not 0 <= chunk_overlap < chunk_size:
        raise ValueError("chunk_overlap 必须 >= 0 且小于 chunk_size")

    cleaned = [
        Block(_clean(b.text), b.heading_path, b.page_no) for b in blocks if _clean(b.text).strip()
    ]
    chunks: list[Chunk] = []
    for block in _pack_small_blocks(cleaned, chunk_size):
        prefix = PATH_SEPARATOR.join(block.heading_path)
        for body in _split_body(block.text, chunk_size, chunk_overlap):
            content = f"{prefix}\n{body}"
            chunks.append(Chunk(len(chunks), content, prefix, block.page_no, len(content)))
    return chunks


def _clean(text: str) -> str:
    text = text.replace("\r\n", "\n").replace("\r", "\n")
    return _CONTROL_CHARS.sub("", text)


def _pack_small_blocks(blocks: list[Block], chunk_size: int) -> list[Block]:
    """同一标题路径下相邻的块，合并后不超过 chunk_size 就合并；页码取第一块的。"""
    packed: list[Block] = []
    for block in blocks:
        if packed and packed[-1].heading_path == block.heading_path:
            merged_len = len(packed[-1].text.strip()) + 2 + len(block.text.strip())
            if merged_len <= chunk_size:
                packed[-1] = Block(
                    packed[-1].text.strip() + "\n\n" + block.text.strip(),
                    block.heading_path,
                    packed[-1].page_no,
                )
                continue
        packed.append(block)
    return packed


# ---------------------------------------------------------------------------
# 正文切分
# ---------------------------------------------------------------------------


def _split_body(text: str, size: int, overlap: int) -> list[str]:
    text = text.strip()
    if len(text) <= size:
        return [text]

    units: list[str] = []
    for unit in _to_units(text):
        units.extend(_hard_split(unit, size, overlap) if len(unit) > size else [unit])

    chunks: list[str] = []
    cur: list[str] = []  # 当前块的单元，开头可能是上一块带过来的重叠部分
    cur_len = 0
    new_units = 0  # 当前块里"新"单元（非重叠）的数量
    i = 0
    while i < len(units):
        unit = units[i]
        if cur_len + len(unit) <= size:
            cur.append(unit)
            cur_len += len(unit)
            new_units += 1
            i += 1
            continue
        if new_units == 0:
            # 开头的重叠部分占掉了空间，放不下下一个单元：丢掉重叠，让这个单元独立开头。
            # 单元长度 <= size，所以丢掉重叠后一定放得下，不会死循环
            cur, cur_len = [], 0
            continue
        chunks.append("".join(cur).strip())
        cur, cur_len = _overlap_tail(cur, overlap)
        new_units = 0
    if new_units:
        chunks.append("".join(cur).strip())
    return [c for c in chunks if c]


def _overlap_tail(units: list[str], overlap: int) -> tuple[list[str], int]:
    """取上一块末尾若干个完整单元作为下一块的开头，总长不超过 overlap。"""
    tail: list[str] = []
    total = 0
    for unit in reversed(units):
        if total + len(unit) > overlap:
            break
        tail.append(unit)
        total += len(unit)
    tail.reverse()
    return tail, total


def _to_units(text: str) -> list[str]:
    """把文本拆成"单元"（句子或一行），所有单元首尾相接恰好还原原文（包括换行和空白）。"""
    units: list[str] = []
    # 先按换行拆行，换行符归入前一行：代码块、列表、表格的每一行天然是一个单元
    for piece in re.split(r"(?<=\n)", text):
        units.extend(_split_sentences(piece))
    return [u for u in units if u]


def _split_sentences(line: str) -> list[str]:
    out: list[str] = []
    start = 0
    i, n = 0, len(line)
    while i < n:
        c = line[i]
        is_end = c in _CJK_END or (c in _ASCII_END and (i + 1 == n or line[i + 1].isspace()))
        if not is_end:
            i += 1
            continue
        j = i + 1
        while j < n and (line[j] in _CJK_END or line[j] in _CLOSERS):
            j += 1  # "！！"、"。”" 这类连续的结束符和收尾符号属于同一句
        while j < n and line[j] in " \t":
            j += 1  # 句后的空白归入本句，保证拼接后还原原文
        out.append(line[start:j])
        start = i = j
    if start < n:
        out.append(line[start:])
    return out


def _hard_split(unit: str, size: int, overlap: int) -> list[str]:
    """单个单元超过 size：按长度切，优先在逗号、空格等处断开，相邻片段重叠 overlap。"""
    pieces: list[str] = []
    start, n = 0, len(unit)
    while start < n:
        end = min(start + size, n)
        if end < n:
            window_start = end - int(size * _SOFT_BREAK_WINDOW)
            cut = max(unit.rfind(ch, window_start, end) for ch in _SOFT_BREAKS)
            if cut > start:
                end = cut + 1  # 断点字符留在前一片
        pieces.append(unit[start:end])
        if end >= n:
            break
        # 下一片从 end - overlap 开始，但必须前进，否则重叠过大时会原地踏步
        start = max(end - overlap, start + 1)
    return pieces
