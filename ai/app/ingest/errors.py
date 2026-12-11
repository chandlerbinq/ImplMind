"""入库过程中的错误分类，决定要不要重试。

重试没有意义的错误（文件损坏、加密、扫描件、路径非法……）直接让任务失败，不再等待 5 秒和 30 秒。
文档 5.6 规定的是"最多 3 次"，更早失败仍然符合。

error_msg 会展示给用户，所以所有消息都只描述原因，不包含文档内容、文件路径或密钥。
"""


class IngestError(Exception):
    """入库失败。message 可以直接作为 document.error_msg 展示给用户。"""


class PermanentIngestError(IngestError):
    """重试也不会成功：文件本身有问题，或任务与数据库记录不符。"""


class RetryableIngestError(IngestError):
    """可能是暂时性的：模型接口超时、数据库连接中断、共享卷暂时不可读等。"""


class ConfigurationError(Exception):
    """配置有误导致无法工作，重试没有意义（如认证失败）。

    消息只说明该检查哪个配置，不含密码或服务端返回的原文。入口把它映射成退出码 2，
    与"缺少必填配置"同类：一行清晰的说明，而不是一屏堆栈。
    """
