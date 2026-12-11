"""模型调用的错误类型。

异常消息只描述发生了什么，不包含请求内容（用户问题、文档片段）和密钥，
调用方可以放心写进日志；SSE 对外只给固定文案，见 ARCHITECTURE.md 5.5。
"""


class ModelCallError(Exception):
    """模型接口调用失败（网络、鉴权、限流、服务端错误等）。"""


class EmbeddingError(ModelCallError):
    """向量化失败，或返回的向量不符合约定（数量、维度）。"""


class LlmError(ModelCallError):
    """大模型调用失败。"""


class LlmTimeoutError(LlmError):
    """首 token 或总耗时超过上限（ARCHITECTURE.md 7.3）。"""
