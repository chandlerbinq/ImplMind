"""从回答里的 [n] 标注确定引用了哪些资料（规则与原因见 docs/adr/0005-chat-contract.md）。"""

import re
from collections.abc import Sequence

from app.prompts.qa import CITATION_MARKER, NOT_FOUND_PHRASE
from app.retrieval.search import RetrievedChunk

_SEPARATORS = re.compile(r"\s*[,，、]\s*")


def referenced_indexes(answer: str, count: int) -> list[int]:
    """回答里出现的有效资料编号（1..count），去重，从小到大。越界的编号（模型编造的）忽略。"""
    found: set[int] = set()
    for match in CITATION_MARKER.finditer(answer):
        for part in _SEPARATORS.split(match.group(1)):
            number = int(part)
            if 1 <= number <= count:
                found.add(number)
    return sorted(found)


def build_citations(answer: str, chunks: Sequence[RetrievedChunk]) -> list[dict]:
    """chunks 是按提示词里的编号顺序给出的资料（第 1 个编号为 1）。

    只返回回答里被标注的资料；一个有效标注都没有时回退为全部资料，但回答包含"没找到"的固定话术时
    引用为空：模型已经说明资料回答不了问题，再列出一堆资料会让用户误以为答案来自它们。
    字段格式见 ARCHITECTURE.md 5.5，ID 以字符串返回，content 为切片全文。
    """
    indexes = referenced_indexes(answer, len(chunks))
    if not indexes:
        if NOT_FOUND_PHRASE in answer:
            return []
        indexes = list(range(1, len(chunks) + 1))
    return [
        {
            "index": index,
            "chunkId": str(chunks[index - 1].chunk_id),
            "docId": str(chunks[index - 1].doc_id),
            "docName": chunks[index - 1].doc_name,
            "pageNo": chunks[index - 1].page_no,
            "headingPath": chunks[index - 1].heading_path,
            "content": chunks[index - 1].content,
        }
        for index in indexes
    ]
