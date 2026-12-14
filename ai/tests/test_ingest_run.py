"""Worker 进程入口：启动即校验配置、优雅退出、端到端。每个用例起真实子进程。"""

import asyncio
import hashlib
import os
import signal
import subprocess
import sys
import time
from pathlib import Path

import pytest

from app.ingest.run import missing_settings
from tests.conftest import PG_DB, PG_PASSWORD, PG_USER, REDIS_TEST_PASSWORD
from tests.db_helpers import fetch_one, seed

AI_DIR = Path(__file__).resolve().parents[1]
SECRET_VALUES = ("sk-super-secret-embedding-key", "redis-super-secret-pw", "pg-super-secret-pw")


def worker_env(**overrides: str) -> dict[str, str]:
    """子进程的最小环境：不继承本机的任何变量（尤其不要读到开发者真实的 .env 密钥）。"""
    env = {
        "PATH": os.environ["PATH"],
        "HOME": "/nonexistent",
        "INTERNAL_TOKEN": "t" * 32,
        "EMBEDDING_API_KEY": SECRET_VALUES[0],
        "REDIS_PASSWORD": SECRET_VALUES[1],
        # Worker 只需要受限角色的口令；属主口令（POSTGRES_PASSWORD）故意不给，证明不需要它
        "AI_DB_PASSWORD": SECRET_VALUES[2],
        "LOG_LEVEL": "INFO",
        # 彻底隔离：不读开发者仓库根目录里真实的 .env。否则测试会读到真实密钥、连上本机真实的
        # Postgres 和 Redis，结果还会因机器而异（CI 里没有 .env）
        "IMPLMIND_ENV_FILE": "",
    }
    env.update(overrides)
    return env


def start_worker(env: dict[str, str]) -> subprocess.Popen:
    # 不使用仓库根目录的 .env：_ROOT_ENV 在测试里指向开发者的真实文件，所以让子进程的工作目录
    # 无关紧要，真正隔离靠上面最小化的环境变量 + 下面的 CONFIG_ENV_FILE 之外的变量全部显式给出
    return subprocess.Popen(  # noqa: S603
        [sys.executable, "-m", "app.ingest.run"],
        cwd=AI_DIR,
        env=env,
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        text=True,
    )


READY_MARKER = "Worker 启动"


def wait_until_ready(proc: subprocess.Popen, timeout: float = 30) -> None:
    """等到 Worker 打出"启动"日志，再继续。

    比固定睡眠既快又可靠：该日志在信号处理器注册之后、进入消费循环之前打出，看到它就说明
    SIGTERM 会被优雅处理；而固定睡眠在慢机器上可能不够，进程还没装好处理器就收到信号会被直接杀掉，
    测试随机失败。
    """
    import threading

    ready = threading.Event()
    seen: list[str] = []

    def pump() -> None:
        for line in proc.stdout:  # type: ignore[union-attr]
            seen.append(line)
            if READY_MARKER in line:
                ready.set()
                return

    # 只有读到标志之前由这个线程消费 stdout；之后交还给 communicate()
    threading.Thread(target=pump, daemon=True).start()
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        if ready.wait(0.1):
            proc._seen_stdout = "".join(seen)  # type: ignore[attr-defined]
            return
        if proc.poll() is not None:
            err = proc.stderr.read() if proc.stderr else ""  # type: ignore[union-attr]
            pytest.fail(
                f"进程在就绪之前退出了（退出码 {proc.returncode}）\n{''.join(seen)}\n{err[-800:]}"
            )
    proc.kill()
    pytest.fail(f"{timeout} 秒内没有等到“{READY_MARKER}”日志：\n{''.join(seen)[-800:]}")


def finish(proc: subprocess.Popen, timeout: float = 20) -> tuple[int, str, str]:
    try:
        out, err = proc.communicate(timeout=timeout)
    except subprocess.TimeoutExpired:
        proc.kill()
        out, err = proc.communicate()
        pytest.fail(f"进程没有在 {timeout} 秒内退出\nstdout:\n{out[-800:]}\nstderr:\n{err[-800:]}")
    return proc.returncode, getattr(proc, "_seen_stdout", "") + out, err


# ===========================================================================
# 配置检查
# ===========================================================================


def test_missing_settings_lists_only_names() -> None:
    from app.core.config import Settings

    s = Settings(internal_token="a" * 32, _env_file=None)  # type: ignore[call-arg]
    assert missing_settings(s) == ["AI_DB_PASSWORD", "REDIS_PASSWORD", "EMBEDDING_API_KEY"]
    s = Settings(  # type: ignore[call-arg]
        internal_token="a" * 32,
        ai_db_password="x",
        redis_password="y",
        embedding_api_key="z",
        _env_file=None,
    )
    assert missing_settings(s) == []


@pytest.mark.parametrize("absent", ["AI_DB_PASSWORD", "REDIS_PASSWORD", "EMBEDDING_API_KEY"])
def test_process_refuses_to_start_when_a_required_setting_is_missing(absent: str) -> None:
    env = worker_env()
    del env[absent]
    code, out, err = finish(start_worker(env), timeout=30)
    combined = out + err
    assert code == 2  # 字面量：用被测代码里的常量断言会同义反复
    assert absent in combined  # 说清楚缺的是哪一个
    for secret in SECRET_VALUES:
        assert secret not in combined  # 已经配置的密钥绝不能出现在错误输出里


def test_process_refuses_to_start_on_invalid_value_without_echoing_secrets() -> None:
    code, out, err = finish(start_worker(worker_env(EMBEDDING_DIM="768")), timeout=30)
    assert code == 2  # 字面量：用被测代码里的常量断言会同义反复
    assert "embedding_dim" in (out + err).lower()
    for secret in SECRET_VALUES:
        assert secret not in out + err


def test_process_refuses_a_placeholder_internal_token() -> None:
    code, out, err = finish(start_worker(worker_env(INTERNAL_TOKEN="change_me")), timeout=30)
    assert (
        code == 2
    )  # 字面量：用被测代码里的常量断言会同义反复 and "internal_token" in (out + err).lower()


# ===========================================================================
# 端到端：真实进程 + 真实 Postgres + 真实 Redis
# ===========================================================================


@pytest.fixture
def infra_env(pg_container, redis_container, pg_conninfo) -> dict[str, str]:
    return worker_env(
        POSTGRES_HOST=pg_container.get_container_host_ip(),
        POSTGRES_PORT=str(pg_container.get_exposed_port(5432)),
        POSTGRES_DB=PG_DB,
        AI_DB_USER=PG_USER,
        AI_DB_PASSWORD=PG_PASSWORD,
        REDIS_HOST=redis_container.get_container_host_ip(),
        REDIS_PORT=str(redis_container.get_exposed_port(6379)),
        REDIS_PASSWORD=REDIS_TEST_PASSWORD,
    )


def test_sigterm_stops_an_idle_worker_cleanly(infra_env, redis_client) -> None:
    proc = start_worker(infra_env)
    wait_until_ready(proc)
    assert proc.poll() is None, f"进程提前退出了：{proc.communicate()[1][-500:]}"
    proc.send_signal(signal.SIGTERM)
    code, out, err = finish(proc, timeout=15)
    assert code == 0, err[-800:]
    assert "Worker 已停止" in out + err


async def test_a_real_worker_process_indexes_a_document_and_stops_on_sigterm(
    infra_env, redis_client, pool, tmp_path: Path
) -> None:
    data = "# 部署手册\n\n## 3. 安装\n\n先安装依赖，然后启动服务。\n".encode()
    uploads = tmp_path / "uploads"
    (uploads / "1").mkdir(parents=True)
    (uploads / "1" / "a.md").write_bytes(data)
    digest = hashlib.sha256(data).hexdigest()
    s = await seed(
        pool, storage_path="1/a.md", file_hash=digest, file_size=len(data), file_name="手册.md"
    )

    # 子进程用真实的向量化客户端会去访问外网；这里把 Embedding 指向一个本地假服务
    server, base_url = await start_fake_embedding_server()
    infra_env.update(
        UPLOAD_DIR=str(uploads), EMBEDDING_BASE_URL=base_url, EMBEDDING_API_KEY="sk-test"
    )
    try:
        proc = start_worker(infra_env)
        await asyncio.to_thread(wait_until_ready, proc)
        await redis_client.xadd(
            "implmind:ingest",
            {
                "taskId": str(s.task_id),
                "action": "index",
                "docId": str(s.doc_id),
                "kbId": str(s.kb_id),
                "filePath": "1/a.md",
                "fileHash": digest,
            },
        )
        for _ in range(60):
            row = await fetch_one(pool, "SELECT status FROM document WHERE id=%s", (s.doc_id,))
            if row[0] == "READY":
                break
            if proc.poll() is not None:
                pytest.fail(f"Worker 进程意外退出：{proc.communicate()[1][-800:]}")
            await asyncio.sleep(0.5)
        assert row[0] == "READY"
        assert (await fetch_one(pool, "SELECT count(*) FROM chunk WHERE doc_id=%s", (s.doc_id,)))[
            0
        ] == 1
        assert (await redis_client.xpending("implmind:ingest", "ai-workers"))["pending"] == 0

        proc.send_signal(signal.SIGTERM)
        code, out, err = await asyncio.to_thread(finish, proc, 15)
        assert code == 0, err[-800:]
    finally:
        server.close()
        await server.wait_closed()


async def start_fake_embedding_server():
    """本地假的 /v1/embeddings：返回确定的 1024 维向量。"""
    import json

    async def handle(reader: asyncio.StreamReader, writer: asyncio.StreamWriter) -> None:
        head = await reader.readuntil(b"\r\n\r\n")
        length = int(
            next(
                line.split(b":")[1]
                for line in head.split(b"\r\n")
                if line.lower().startswith(b"content-length")
            )
        )
        body = json.loads(await reader.readexactly(length))
        inputs = body["input"] if isinstance(body["input"], list) else [body["input"]]
        data = [
            {"object": "embedding", "index": i, "embedding": [0.1] * 1024}
            for i in range(len(inputs))
        ]
        payload = json.dumps(
            {
                "object": "list",
                "data": data,
                "model": "m",
                "usage": {"prompt_tokens": 1, "total_tokens": 1},
            }
        ).encode()
        header = (
            b"HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n"
            b"Content-Length: %d\r\nConnection: close\r\n\r\n"
        )
        writer.write(header % len(payload) + payload)
        await writer.drain()
        writer.close()

    server = await asyncio.start_server(handle, "127.0.0.1", 0)
    port = server.sockets[0].getsockname()[1]
    return server, f"http://127.0.0.1:{port}/v1"


# ===========================================================================
# 补充：空值、密码、退出时的告警
# ===========================================================================


@pytest.mark.parametrize("name", ["AI_DB_PASSWORD", "REDIS_PASSWORD", "EMBEDDING_API_KEY"])
def test_empty_string_counts_as_missing(name: str) -> None:
    # REDIS_PASSWORD= 这种写法得到的是空串而不是 None。启动即校验的目的是早失败，空串必须算缺失，
    # 否则 Worker 会拿空密码去连有密码的 Redis，到第一次读取才报认证错误
    from app.core.config import Settings

    values = {"ai_db_password": "x", "redis_password": "y", "embedding_api_key": "z"}
    values[name.lower()] = ""
    s = Settings(internal_token="a" * 32, _env_file=None, **values)  # type: ignore[call-arg]
    assert missing_settings(s) == [name]


def test_process_refuses_to_start_when_a_setting_is_empty() -> None:
    code, out, err = finish(start_worker(worker_env(REDIS_PASSWORD="")), timeout=30)
    assert code == 2 and "REDIS_PASSWORD" in out + err


def test_worker_authenticates_to_a_password_protected_redis(infra_env) -> None:
    # 测试用的 Redis 带密码：Worker 能正常启动并运行，说明入口把密码传给了客户端
    proc = start_worker(infra_env)
    wait_until_ready(proc)
    assert proc.poll() is None
    proc.send_signal(signal.SIGTERM)
    code, out, err = finish(proc, timeout=15)
    assert code == 0, err[-800:]
    assert "AuthenticationError" not in out + err


def test_wrong_redis_password_exits_as_a_config_error_without_stack_trace_or_leaks(
    infra_env,
) -> None:
    # 认证失败是配置错误，重试没有意义：像其他配置错误一样，一行清晰的说明加退出码 2，
    # 而不是带着一屏堆栈以退出码 1 崩溃，也不能无限重试把问题藏起来
    wrong = "definitely-the-wrong-password-xyz"
    proc = start_worker({**infra_env, "REDIS_PASSWORD": wrong})
    code, out, err = finish(proc, timeout=30)
    combined = out + err
    assert code == 2, f"退出码应为 2（配置错误），实际 {code}\n{combined[-600:]}"
    assert "REDIS_PASSWORD" in combined  # 告诉运维该检查哪个配置
    assert "Traceback" not in combined  # 不是一屏堆栈
    assert (
        wrong not in combined and REDIS_TEST_PASSWORD not in combined
    )  # 错误的和正确的密码都不泄漏


def test_exit_is_clean_with_no_warnings_on_stderr(infra_env) -> None:
    # 退出时连接池必须被正常关闭：否则 psycopg_pool 会在解释器关闭阶段打出 RuntimeWarning 或线程错误
    proc = start_worker({**infra_env, "PYTHONWARNINGS": "default"})
    wait_until_ready(proc)
    proc.send_signal(signal.SIGTERM)
    code, out, err = finish(proc, timeout=15)
    assert code == 0
    for noise in ("RuntimeWarning", "Traceback", "Exception ignored", "was never closed"):
        assert noise not in err, f"退出时 stderr 出现 {noise!r}：{err[-400:]}"
