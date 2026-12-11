"""上传文件的读取：路径校验、大小、哈希。用真实的临时目录和符号链接，不 mock 文件系统。"""

import hashlib
import os
import stat
from pathlib import Path

import pytest

from app.ingest import files
from app.ingest.errors import PermanentIngestError, RetryableIngestError
from app.ingest.files import read_verified, resolve_upload_path

MB = 1024 * 1024


def sha(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


@pytest.fixture
def upload_dir(tmp_path: Path) -> Path:
    root = tmp_path / "uploads"
    (root / "3").mkdir(parents=True)
    return root


@pytest.fixture
def outside(tmp_path: Path) -> Path:
    """UPLOAD_DIR 之外的一个"机密"文件。"""
    secret = tmp_path / "secret.txt"
    secret.write_text("机密内容", encoding="utf-8")
    return secret


# ===========================================================================
# 路径校验
# ===========================================================================


def test_normal_relative_path_resolves_inside_upload_dir(upload_dir: Path) -> None:
    (upload_dir / "3" / "abc.pdf").write_bytes(b"x")
    assert resolve_upload_path(upload_dir, "3/abc.pdf") == (upload_dir / "3" / "abc.pdf").resolve()


def test_path_to_a_file_that_does_not_exist_yet_is_still_valid(upload_dir: Path) -> None:
    # 路径校验与文件是否存在无关；不存在由读取阶段处理（可重试）
    assert resolve_upload_path(upload_dir, "3/not-yet.pdf").is_relative_to(upload_dir.resolve())


@pytest.mark.parametrize(
    "bad",
    [
        "/etc/passwd",  # 绝对路径
        "../secret.txt",  # 向上穿越
        "3/../../secret.txt",  # 中间穿越
        "3/../../../../etc/passwd",
        "..",
        "3/..",
        "C:/Windows/system.ini",  # Windows 盘符
        "C:\\Windows\\system.ini",
        "3\\..\\..\\x",  # 反斜杠
        "\\\\server\\share\\x",  # UNC
    ],
)
def test_dangerous_paths_are_rejected(upload_dir: Path, bad: str) -> None:
    with pytest.raises(PermanentIngestError):
        resolve_upload_path(upload_dir, bad)


def test_absolute_path_is_rejected_even_when_it_points_inside_upload_dir(upload_dir: Path) -> None:
    # 契约是相对路径（{kbId}/{uuid}.{ext}）。绝对路径哪怕指向目录内部也是格式错误，
    # 说明写入方出了问题，应当暴露出来，而不是被"没有越界"悄悄放行。
    # （越界的绝对路径还会被最后一道"超出上传目录"的检查兜住，所以必须用目录内部的路径才测得出）
    inside = upload_dir / "3" / "a.pdf"
    inside.write_bytes(b"x")
    with pytest.raises(PermanentIngestError, match="相对路径"):
        resolve_upload_path(upload_dir, str(inside))


@pytest.mark.parametrize("bad", ["", "   ", "\t"])
def test_empty_paths_are_rejected(upload_dir: Path, bad: str) -> None:
    with pytest.raises(PermanentIngestError, match="为空"):
        resolve_upload_path(upload_dir, bad)


@pytest.mark.parametrize(
    "bad", ["3/a.pdf\x00.txt", "3/a\nb.pdf", "3/a\rb.pdf", "3/a\x7f.pdf", "3/\x1b[31m.pdf"]
)
def test_control_characters_in_path_are_rejected(upload_dir: Path, bad: str) -> None:
    with pytest.raises(PermanentIngestError, match="非法字符"):
        resolve_upload_path(upload_dir, bad)


def test_symlink_pointing_outside_is_rejected(upload_dir: Path, outside: Path) -> None:
    (upload_dir / "3" / "link.pdf").symlink_to(outside)
    with pytest.raises(PermanentIngestError, match="超出"):
        resolve_upload_path(upload_dir, "3/link.pdf")


def test_symlinked_directory_pointing_outside_is_rejected(upload_dir: Path, outside: Path) -> None:
    (upload_dir / "evil").symlink_to(outside.parent, target_is_directory=True)
    with pytest.raises(PermanentIngestError, match="超出"):
        resolve_upload_path(upload_dir, "evil/secret.txt")


def test_symlink_staying_inside_upload_dir_is_allowed(upload_dir: Path) -> None:
    (upload_dir / "3" / "real.pdf").write_bytes(b"x")
    (upload_dir / "3" / "alias.pdf").symlink_to(upload_dir / "3" / "real.pdf")
    assert (
        resolve_upload_path(upload_dir, "3/alias.pdf") == (upload_dir / "3" / "real.pdf").resolve()
    )


def test_sibling_directory_with_same_prefix_is_not_mistaken_for_inside(tmp_path: Path) -> None:
    # "/x/uploads" 与 "/x/uploads-evil"：不能用字符串前缀判断"在目录内"
    root = tmp_path / "uploads"
    root.mkdir()
    (tmp_path / "uploads-evil").mkdir()
    (root / "link").symlink_to(tmp_path / "uploads-evil", target_is_directory=True)
    with pytest.raises(PermanentIngestError, match="超出"):
        resolve_upload_path(root, "link/x.pdf")


def test_error_messages_do_not_echo_the_path(upload_dir: Path, outside: Path) -> None:
    # 覆盖每一个会抛错的分支：绝对路径、穿越、符号链接逃逸、Windows 路径、控制字符
    (upload_dir / "3" / "shadow-secret-name").symlink_to(outside)
    for bad in (
        "../../etc/shadow-secret-name",
        "/etc/shadow-secret-name",
        "3/shadow-secret-name",  # 符号链接逃逸：走到"超出上传目录"这一最后的分支
        "C:\\shadow-secret-name",
        "3/shadow-secret-name\x00",
    ):
        with pytest.raises(PermanentIngestError) as exc:
            resolve_upload_path(upload_dir, bad)
        assert "shadow-secret-name" not in str(exc.value), bad


# ===========================================================================
# 读取、大小、哈希
# ===========================================================================


def test_reads_content_when_hash_matches(upload_dir: Path) -> None:
    data = "你好，世界".encode()
    path = upload_dir / "3" / "a.md"
    path.write_bytes(data)
    assert read_verified(path, expected_sha256=sha(data), max_bytes=MB) == data


def test_hash_comparison_ignores_case(upload_dir: Path) -> None:
    data = b"abc"
    path = upload_dir / "3" / "a.md"
    path.write_bytes(data)
    assert read_verified(path, expected_sha256=sha(data).upper(), max_bytes=MB) == data


def test_hash_mismatch_is_permanent(upload_dir: Path) -> None:
    path = upload_dir / "3" / "a.md"
    path.write_bytes("被替换后的内容".encode())
    with pytest.raises(PermanentIngestError, match="哈希"):
        read_verified(path, expected_sha256=sha("原始内容".encode()), max_bytes=MB)


def test_file_larger_than_limit_is_rejected_before_reading(upload_dir: Path, monkeypatch) -> None:
    path = upload_dir / "3" / "big.bin"
    path.write_bytes(b"0" * 2000)
    reads = []
    real_open = Path.open

    def spying_open(self, *a, **kw):
        f = real_open(self, *a, **kw)
        original_read = f.read
        f.read = lambda *args: (reads.append(1), original_read(*args))[1]
        return f

    monkeypatch.setattr(Path, "open", spying_open)
    with pytest.raises(PermanentIngestError, match="过大"):
        read_verified(path, expected_sha256="0" * 64, max_bytes=1000)
    assert reads == []  # 看到大小超限就放弃，没有去读内容


def test_file_exactly_at_the_limit_is_accepted(upload_dir: Path) -> None:
    data = b"0" * 1000
    path = upload_dir / "3" / "edge.bin"
    path.write_bytes(data)
    assert read_verified(path, expected_sha256=sha(data), max_bytes=1000) == data
    path.write_bytes(data + b"0")
    with pytest.raises(PermanentIngestError, match="过大"):
        read_verified(path, expected_sha256=sha(data), max_bytes=1000)


def test_file_that_grows_while_being_read_is_rejected(upload_dir: Path, monkeypatch) -> None:
    # 文件系统层面的大小（fstat）看起来合规，但读出来的字节数超限：按实际读取量再拦一次
    path = upload_dir / "3" / "grow.bin"
    path.write_bytes(b"0" * 3000)
    monkeypatch.setattr(files, "_READ_CHUNK", 1000)
    real_fstat = os.fstat

    def lying_fstat(fd):
        info = real_fstat(fd)
        return os.stat_result(
            (
                info.st_mode,
                info.st_ino,
                info.st_dev,
                info.st_nlink,
                info.st_uid,
                info.st_gid,
                10,
                *info[7:],
            )
        )

    monkeypatch.setattr(files.os, "fstat", lying_fstat)
    with pytest.raises(PermanentIngestError, match="过大"):
        read_verified(path, expected_sha256="0" * 64, max_bytes=2000)


def test_missing_file_is_retryable(upload_dir: Path) -> None:
    # 共享卷偶发的挂载延迟：值得重试，不能一次就判死
    with pytest.raises(RetryableIngestError, match="找不到"):
        read_verified(upload_dir / "3" / "missing.pdf", expected_sha256="0" * 64, max_bytes=MB)


def test_directory_is_permanent(upload_dir: Path) -> None:
    with pytest.raises(PermanentIngestError, match="普通文件"):
        read_verified(upload_dir / "3", expected_sha256="0" * 64, max_bytes=MB)


@pytest.mark.skipif(os.geteuid() == 0, reason="root 可以读取任何文件，权限测试没有意义")
def test_unreadable_file_is_retryable(upload_dir: Path) -> None:
    path = upload_dir / "3" / "locked.pdf"
    path.write_bytes(b"x")
    path.chmod(0)
    try:
        with pytest.raises(RetryableIngestError, match="无法读取"):
            read_verified(path, expected_sha256="0" * 64, max_bytes=MB)
    finally:
        path.chmod(stat.S_IRUSR | stat.S_IWUSR)


def test_fifo_is_not_a_regular_file_and_does_not_block(upload_dir: Path) -> None:
    # 如果有人把文件换成命名管道，读取会永远阻塞：必须在读取之前用 fstat 识别出来。
    # 用独立线程加超时运行：万一实现退化为会阻塞，这里快速失败，而不是把 CI 拖到作业超时
    import threading

    fifo = upload_dir / "3" / "pipe"
    os.mkfifo(fifo)
    # 在另一端挂一个读写者，让 open() 本身不阻塞，才能走到 fstat 检查
    fd = os.open(fifo, os.O_RDWR | os.O_NONBLOCK)
    outcome: list[BaseException | bytes] = []

    def attempt() -> None:
        try:
            outcome.append(read_verified(fifo, expected_sha256="0" * 64, max_bytes=MB))
        except BaseException as exc:  # noqa: BLE001  要把任何结果都带回主线程
            outcome.append(exc)

    worker = threading.Thread(target=attempt, daemon=True)
    worker.start()
    worker.join(timeout=5)
    try:
        assert not worker.is_alive(), "读取命名管道被阻塞了：没有在读取前识别出它不是普通文件"
        assert isinstance(outcome[0], PermanentIngestError) and "普通文件" in str(outcome[0])
    finally:
        os.close(fd)


def test_empty_file_with_matching_hash_reads_as_empty_bytes(upload_dir: Path) -> None:
    path = upload_dir / "3" / "empty.md"
    path.write_bytes(b"")
    assert read_verified(path, expected_sha256=sha(b""), max_bytes=MB) == b""


def test_error_messages_do_not_contain_file_content_or_path(upload_dir: Path) -> None:
    path = upload_dir / "3" / "secret-file-name.md"
    path.write_bytes("客户机密正文".encode())
    with pytest.raises(PermanentIngestError) as exc:
        read_verified(path, expected_sha256="0" * 64, max_bytes=MB)
    assert "客户机密" not in str(exc.value) and "secret-file-name" not in str(exc.value)


def test_checks_use_the_opened_file_not_the_path_after_the_fact(
    upload_dir: Path, monkeypatch, tmp_path: Path
) -> None:
    # TOCTOU：open 之后、检查之前，路径被换成了别的东西（这里是指向目录的符号链接）。
    # 检查必须针对已经打开的那个文件（fstat），而不是重新按路径去查（path.stat）：
    # 前者看到的仍是原来的普通文件，读取成功；后者会看到目录，误判为"不是普通文件"
    data = b"original content"
    path = upload_dir / "3" / "swap.md"
    path.write_bytes(data)
    elsewhere = tmp_path / "some-dir"
    elsewhere.mkdir()
    real_open = Path.open

    def swapping_open(self, *args, **kwargs):
        handle = real_open(self, *args, **kwargs)  # 先拿到原文件的描述符
        self.unlink()
        self.symlink_to(elsewhere, target_is_directory=True)  # 再把路径换成目录
        return handle

    monkeypatch.setattr(Path, "open", swapping_open)
    assert read_verified(path, expected_sha256=sha(data), max_bytes=MB) == data
