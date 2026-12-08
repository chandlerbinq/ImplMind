"""读取上传文件：路径校验、大小限制、哈希核对。

文件由 Java 写入共享卷（UPLOAD_DIR），路径形如 {kbId}/{uuid}.{ext}，存在 document.storage_path。
Python 不信任这个值：即使它来自数据库，也要验证它没有逃出 UPLOAD_DIR，
并核对文件内容与登记的 SHA-256 一致。
"""

import hashlib
import logging
import os
import stat
from pathlib import Path, PurePosixPath

from app.ingest.errors import PermanentIngestError, RetryableIngestError

logger = logging.getLogger(__name__)

_READ_CHUNK = 1024 * 1024


def resolve_upload_path(upload_dir: Path, storage_path: str) -> Path:
    """把相对路径解析为 UPLOAD_DIR 之内的真实路径；任何越界都抛出 PermanentIngestError。

    错误消息不回显路径本身：路径是外部输入，可能很长或含控制字符，且会展示给用户。
    """
    if not storage_path or not storage_path.strip():
        raise PermanentIngestError("文件路径为空")
    if any(ord(ch) < 32 or ord(ch) == 127 for ch in storage_path):
        raise PermanentIngestError("文件路径含有非法字符")

    relative = PurePosixPath(storage_path)
    # Windows 风格的路径在 POSIX 下不会被识别成绝对路径，也一并拒绝
    if (
        relative.is_absolute()
        or "\\" in storage_path
        or (len(storage_path) > 1 and storage_path[1] == ":")
    ):
        raise PermanentIngestError("文件路径必须是相对路径")
    if ".." in relative.parts:
        raise PermanentIngestError("文件路径不能包含 ..")

    root = upload_dir.resolve()
    # resolve() 会跟随符号链接：指向 UPLOAD_DIR 之外的链接在这里暴露出来
    target = (root / relative).resolve()
    if not target.is_relative_to(root):
        raise PermanentIngestError("文件路径超出了上传目录")
    return target


def read_verified(path: Path, *, expected_sha256: str, max_bytes: int) -> bytes:
    """读取文件并核对大小与 SHA-256。

    - 不存在、暂时读不到：可重试（共享卷偶发问题）；
    - 不是普通文件、太大、哈希不符：重试没有意义。
    """
    try:
        # 先打开，再用 fstat 检查**已经打开的这个文件**：如果先按路径检查、再按路径打开，
        # 两步之间文件可能被替换成别的东西（TOCTOU 竞态）。fstat 查的是描述符，不会被路径变化欺骗
        with path.open("rb") as f:
            info = os.fstat(f.fileno())
            if not stat.S_ISREG(info.st_mode):
                raise PermanentIngestError("目标不是普通文件")
            if info.st_size > max_bytes:
                raise PermanentIngestError(f"文件过大（超过 {max_bytes // (1024 * 1024)}MB）")

            digest = hashlib.sha256()
            parts: list[bytes] = []
            read = 0
            while chunk := f.read(_READ_CHUNK):
                read += len(chunk)
                if read > max_bytes:  # 文件在读取过程中变大
                    raise PermanentIngestError(f"文件过大（超过 {max_bytes // (1024 * 1024)}MB）")
                digest.update(chunk)
                parts.append(chunk)
    except FileNotFoundError as exc:
        raise RetryableIngestError("上传文件暂时找不到") from exc
    except PermissionError as exc:
        raise RetryableIngestError("上传文件暂时无法读取") from exc
    except IsADirectoryError as exc:
        raise PermanentIngestError("目标不是普通文件") from exc
    except OSError as exc:
        raise RetryableIngestError(f"读取上传文件失败（{type(exc).__name__}）") from exc

    if digest.hexdigest() != expected_sha256.lower():
        raise PermanentIngestError("文件内容与登记的哈希不一致，文件可能已损坏或被替换")
    return b"".join(parts)
