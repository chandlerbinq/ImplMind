"""解析统一入口：按 document.file_type 选择解析器。"""

from pathlib import PurePath

from app.ingest.docx_parser import parse_docx
from app.ingest.markdown_parser import parse_markdown
from app.ingest.models import ParsedDocument, ParseError
from app.ingest.pdf_parser import parse_pdf

# document.file_type 的取值由 Java 侧写入（上传时已校验扩展名与文件头 magic bytes，见 7.1）。
# 这里以它为准，不再根据文件名猜测类型。
_PARSERS = {
    "pdf": parse_pdf,
    "docx": parse_docx,
    "md": parse_markdown,
}


def parse_document(data: bytes, file_type: str, file_name: str) -> ParsedDocument:
    parser = _PARSERS.get(file_type.lower().lstrip("."))
    if parser is None:
        raise ParseError(f"不支持的文件类型：{file_type}")
    return parser(data, document_title(file_name))


def document_title(file_name: str) -> str:
    """标题路径的第一项：原始文件名去掉扩展名（如 "部署手册.pdf" → "部署手册"）。"""
    stem = PurePath(file_name).stem.strip()
    return stem or file_name.strip() or "未命名文档"
