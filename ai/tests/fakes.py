"""测试用的替身：假向量化客户端、假检索、假大模型。不访问网络和数据库，输出确定、可比较。"""

import hashlib

from app.llm.chat import TokenDelta, Usage
from app.llm.errors import EmbeddingError
from app.retrieval.search import RetrievedChunk

DIM = 1024


def vector_for(text: str) -> list[float]:
    """同样的文本总是得到同样的向量；不同的文本得到不同的向量（用于验证内容与向量一一对应）。"""
    hot = int.from_bytes(hashlib.sha256(text.encode()).digest()[:4], "big") % DIM
    v = [0.0] * DIM
    v[hot] = 1.0
    return v


class FakeEmbedder:
    def __init__(self, *, fail_times: int = 0, error: Exception | None = None) -> None:
        self.calls: list[list[str]] = []
        self._fail_times = fail_times
        self._error = error or EmbeddingError("向量化请求失败（APITimeoutError）")

    async def embed(self, texts: list[str]) -> list[list[float]]:
        self.calls.append(list(texts))
        if self._fail_times > 0:
            self._fail_times -= 1
            raise self._error
        return [vector_for(t) for t in texts]


def mixed_vector(weights: dict[int, float]) -> list[float]:
    """按指定维度的权重构造单位向量。两个这样的向量的余弦相似度可以手算：
    mixed_vector({0: 1}) 与 mixed_vector({0: 3, 1: 4}) 的相似度是 3/5 = 0.6。"""
    v = [0.0] * DIM
    for index, weight in weights.items():
        v[index] = weight
    norm = sum(x * x for x in v) ** 0.5
    return [x / norm for x in v]


# ---------------------------------------------------------------------------
# 问答测试用的假检索和假大模型：不访问数据库和网络
# ---------------------------------------------------------------------------

CHUNK_TEXT = "资料正文-ZX9Q-机密"  # 每份资料正文的前缀，用来断言"不应出现在日志里"


def chunk(n: int, score: float, **kwargs) -> RetrievedChunk:
    base = dict(
        chunk_id=100 + n,
        doc_id=10 + n,
        doc_name=f"文档{n}.pdf",
        content=f"{CHUNK_TEXT}{n}",
        heading_path=f"标题{n}",
        page_no=n,
        score=score,
    )
    return RetrievedChunk(**{**base, **kwargs})


class FakeRetrieval:
    def __init__(self, chunks=(), error: Exception | None = None) -> None:
        self._chunks = list(chunks)
        self._error = error
        self.calls: list[tuple] = []

    async def retrieve(self, query, kb_ids):
        self.calls.append((query, list(kb_ids)))
        if self._error:
            raise self._error
        return list(self._chunks)


class FakeLlm:
    """按脚本产出事件；脚本里的异常会在对应位置抛出。记录收到的消息，以及流是否被关闭。"""

    def __init__(self, script=()) -> None:
        self._script = list(script)
        self.calls: list[list[dict]] = []
        self.closed = False

    async def stream(self, messages):
        self.calls.append(messages)
        try:
            for item in self._script:
                if isinstance(item, BaseException):
                    raise item
                yield item
        finally:
            self.closed = True


DEFAULT_USAGE = Usage(120, 30)


def answer_script(*texts: str, usage: Usage | None = DEFAULT_USAGE):
    return [*(TokenDelta(t) for t in texts), *([usage] if usage else [])]
