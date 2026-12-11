"""关键词检索用的分词（ARCHITECTURE.md 第 6 节）。

chunk.tsv 的写法：用 jieba 分词，词元以空格连接后交给 PostgreSQL：
    to_tsvector('simple', :tokens)
查询侧（M4）必须使用同一个函数，再 plainto_tsquery('simple', :tokens)，两边的分词一致才能匹配上。

M1 只负责写入；检索逻辑留到 M4。
"""

import logging
import os
import tempfile
import threading
import warnings
from pathlib import Path

logger = logging.getLogger(__name__)

_lock = threading.Lock()
_jieba = None


def _load():
    """延迟加载 jieba：首次分词要构建词典（约 0.3 秒），不拖慢不需要分词的进程启动。"""
    global _jieba
    with _lock:
        if _jieba is None:
            # jieba 0.42.1（2020 年发布）的源码里有无效的转义序列，Python 3.13 导入时会告警。
            # 只在导入它的这一刻屏蔽，不做全局屏蔽，免得掩盖我们自己代码里将来的同类问题。
            with warnings.catch_warnings():
                warnings.simplefilter("ignore", SyntaxWarning)
                import jieba

            # 词典缓存默认写在系统临时目录下一个不确定的位置；显式指定，避免容器里因目录
            # 不可写而每次启动都重建词典。目录由环境变量 JIEBA_CACHE_DIR 覆盖。
            cache_dir = Path(os.environ.get("JIEBA_CACHE_DIR") or tempfile.gettempdir())
            cache_dir.mkdir(parents=True, exist_ok=True)
            jieba.dt.tmp_dir = str(cache_dir)
            jieba.setLogLevel(logging.WARNING)  # 屏蔽 "Building prefix dict ..." 之类的 INFO 输出
            jieba.initialize()
            _jieba = jieba
        return _jieba


def to_tsv_tokens(text: str) -> str:
    """把文本分词，返回以单个空格连接的词元。纯标点、纯空白的词元被丢弃。"""
    jieba = _load()
    tokens = [t for t in jieba.lcut(text) if _is_word(t)]
    return " ".join(tokens)


def _is_word(token: str) -> bool:
    # 至少含一个字母、数字或汉字。"，" "。" " " "->" 这类对检索没有意义
    return any(ch.isalnum() for ch in token)
