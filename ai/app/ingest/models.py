"""解析器的输出结构，也是切分器的输入。"""

from dataclasses import dataclass, field


@dataclass(frozen=True)
class Block:
    """文档中一段带来源信息的文本。

    heading_path 是从根到当前位置的标题链，如 ["部署手册", "3. 安装", "3.2 数据库配置"]；
    第一项始终是文档名（没有标题结构时路径只有文档名）。标题本身不会再作为正文块出现。
    page_no 只有 PDF 有（从 1 开始）；Markdown 和 Word 没有页的概念，为 None。
    """

    text: str
    heading_path: tuple[str, ...]
    page_no: int | None = None


@dataclass(frozen=True)
class PageLine:
    """PDF 一页中的一行文字，带字号和它在页面上的纵向位置（相对值：0 是页面顶部，1 是底部）。

    位置用来识别页眉页脚；字号用来推断标题。
    """

    text: str
    size: float
    y0: float = 0.5
    y1: float = 0.5


@dataclass
class ParsedDocument:
    blocks: list[Block] = field(default_factory=list)
    # 是否识别到了可靠的标题结构。False 时切分器按"页 + 固定长度"降级（ARCHITECTURE.md 7.2）
    has_structure: bool = True


class ParseError(Exception):
    """文件无法解析（损坏、加密、格式不符等）。

    消息会写入 document.error_msg 并展示给用户，所以只描述原因，不包含文件内容。
    """
