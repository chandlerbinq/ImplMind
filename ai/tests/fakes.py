"""测试用的假向量化客户端：不访问网络，输出确定、可比较。"""

import hashlib

from app.llm.errors import EmbeddingError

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
