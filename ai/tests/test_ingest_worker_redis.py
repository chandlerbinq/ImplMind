"""入库 Worker 与真实 Redis Stream 的集成：消费者组、确认、崩溃恢复（5.6）。

假 Redis 测不到这些行为：消费者组的创建、读取起点、待处理列表、XAUTOCLAIM。
"""

import asyncio
import hashlib
import time
from pathlib import Path

import pytest
import redis.asyncio as aioredis

from app.core.config import Settings
from app.ingest.repository import IngestRepository
from app.ingest.worker import IngestWorker
from tests.db_helpers import fetch_one, insert_task, seed
from tests.fakes import FakeEmbedder

MD = "# 部署手册\n\n## 3. 安装\n\n先安装依赖，然后启动服务。\n".encode()
STREAM = "implmind:ingest"
GROUP = "ai-workers"


@pytest.fixture
def env(pool, redis_client: aioredis.Redis, tmp_path: Path):
    class Env:
        pass

    e = Env()
    e.pool, e.redis = pool, redis_client
    e.upload_dir = tmp_path / "uploads"
    (e.upload_dir / "1").mkdir(parents=True)
    e.repo = IngestRepository(pool)
    e.settings = Settings(  # type: ignore[call-arg]
        internal_token="a" * 32, upload_dir=e.upload_dir, _env_file=None
    )

    def make_worker(name: str = "w1", **kw) -> IngestWorker:
        async def no_sleep(_: float) -> None:
            return None

        kwargs = {
            "settings": e.settings,
            "redis": redis_client,
            "repository": e.repo,
            "embedder": FakeEmbedder(),
            "consumer_name": name,
            "sleep": no_sleep,
        }
        kwargs.update(kw)
        return IngestWorker(**kwargs)

    e.make_worker = make_worker
    return e


async def make_task(env, name: str = "a.md", data: bytes = MD, **kw):
    (env.upload_dir / "1" / name).write_bytes(data)
    digest = hashlib.sha256(data).hexdigest()
    s = await seed(
        env.pool,
        storage_path=f"1/{name}",
        file_hash=digest,
        file_size=len(data),
        file_name=name,
        **kw,
    )
    return s, digest


async def registered_path(env, s) -> str:
    """文档在数据库里登记的路径。消息里的 filePath 必须与它一致，否则 Worker 会拒绝。"""
    return (
        await fetch_one(env.pool, "SELECT storage_path FROM document WHERE id=%s", (s.doc_id,))
    )[0]


async def xadd(env, s, digest: str, action: str = "index", **override) -> str:
    fields = {
        "taskId": str(s.task_id),
        "action": action,
        "docId": str(s.doc_id),
        "kbId": str(s.kb_id),
        "filePath": await registered_path(env, s),
        "fileHash": digest,
    }
    fields.update(override)
    return await env.redis.xadd(STREAM, fields)


async def pending_count(env) -> int:
    summary = await env.redis.xpending(STREAM, GROUP)
    return summary["pending"]


async def status(env, s) -> str:
    return (await fetch_one(env.pool, "SELECT status FROM ingest_task WHERE id=%s", (s.task_id,)))[
        0
    ]


# ===========================================================================
# 消费者组
# ===========================================================================


async def test_ensure_group_is_idempotent(env) -> None:
    worker = env.make_worker()
    await worker.ensure_group()
    await worker.ensure_group()  # 第二次是 BUSYGROUP，必须被吞掉
    await env.make_worker("w2").ensure_group()  # 多个 Worker 各自启动也一样
    groups = await env.redis.xinfo_groups(STREAM)
    assert [g["name"] for g in groups] == [GROUP]


async def test_ensure_group_creates_the_stream_if_missing(env) -> None:
    assert not await env.redis.exists(STREAM)
    await env.make_worker().ensure_group()
    assert await env.redis.exists(STREAM)  # Worker 可以先于 Java 启动


async def test_other_redis_errors_in_group_creation_are_not_swallowed(env) -> None:
    await env.redis.set(STREAM, "not-a-stream")  # 同名键类型不对：WRONGTYPE，不是 BUSYGROUP
    with pytest.raises(Exception, match="WRONGTYPE"):
        await env.make_worker().ensure_group()


async def test_messages_added_before_the_group_exists_are_not_lost(env) -> None:
    # Java 完全可能在任何 Worker 启动之前就投递了消息。如果消费者组从 "$"（只读新消息）开始创建，
    # 这些消息就永远丢了：任务停在 PENDING，补偿投递也不会再发（published_at 已写）
    s, digest = await make_task(env)
    await xadd(env, s, digest)  # 先于组存在
    worker = env.make_worker()
    await worker.ensure_group()
    await worker.run_once()
    assert await status(env, s) == "SUCCEEDED"


# ===========================================================================
# 正常消费与确认
# ===========================================================================


async def test_message_is_consumed_processed_and_acknowledged(env) -> None:
    worker = env.make_worker()
    await worker.ensure_group()
    s, digest = await make_task(env)
    await xadd(env, s, digest)

    assert await worker.run_once() == 1

    assert await status(env, s) == "SUCCEEDED"
    assert await pending_count(env) == 0  # 确认之后待处理列表是空的
    assert (
        await fetch_one(
            env.pool, "SELECT status, chunk_count FROM document WHERE id=%s", (s.doc_id,)
        )
    ) == ("READY", 1)


async def test_run_once_returns_zero_when_the_stream_is_empty(env) -> None:
    worker = env.make_worker()
    await worker.ensure_group()
    started = asyncio.get_event_loop().time()
    # 缩短阻塞时间以免拖慢测试；不改变被测逻辑
    import app.ingest.worker as module

    original = module.READ_BLOCK_MS
    module.READ_BLOCK_MS = 100
    try:
        assert await worker.run_once() == 0
    finally:
        module.READ_BLOCK_MS = original
    assert asyncio.get_event_loop().time() - started < 3


async def test_each_message_is_delivered_to_only_one_worker(env) -> None:
    # 消费者组的核心语义：同一条消息只交给组内的一个消费者
    w1, w2 = env.make_worker("w1"), env.make_worker("w2")
    await w1.ensure_group()
    tasks = []
    for i in range(6):
        s, digest = await make_task(
            env, f"{i}.md", MD + f"\n第{i}段。".encode(), username=f"u{i}", kb_name=f"kb{i}"
        )
        tasks.append(s)
        await xadd(env, s, digest)

    import app.ingest.worker as module

    module.READ_BLOCK_MS = 100
    try:
        await asyncio.gather(*[w.run_once() for w in (w1, w2) for _ in range(3)])
    finally:
        module.READ_BLOCK_MS = 5000

    assert [await status(env, s) for s in tasks] == ["SUCCEEDED"] * 6
    assert await pending_count(env) == 0
    # 每个任务只被处理了一次
    attempts = [
        (await fetch_one(env.pool, "SELECT attempts FROM ingest_task WHERE id=%s", (s.task_id,)))[0]
        for s in tasks
    ]
    assert attempts == [1] * 6


async def test_malformed_message_is_acked_and_does_not_stay_pending(env) -> None:
    worker = env.make_worker()
    await worker.ensure_group()
    await env.redis.xadd(STREAM, {"hello": "world"})  # 没有 taskId
    await worker.run_once()
    assert await pending_count(env) == 0


async def test_failed_task_message_is_also_acknowledged(env) -> None:
    worker = env.make_worker()
    await worker.ensure_group()
    s, digest = await make_task(env, "bad.md", "正文".encode("gbk"))
    await xadd(env, s, digest)
    await worker.run_once()
    assert await status(env, s) == "FAILED"
    assert await pending_count(env) == 0  # 失败到终态也要确认，否则会被无限回收


# ===========================================================================
# 崩溃恢复：XAUTOCLAIM（5.6）
# ===========================================================================


async def crash_after_reading(env, consumer: str) -> str:
    """让一个消费者读到消息但不处理也不确认，模拟 Worker 在处理过程中崩溃。"""
    response = await env.redis.xreadgroup(GROUP, consumer, {STREAM: ">"}, count=1)
    return response[0][1][0][0]


async def test_unacknowledged_message_of_a_crashed_worker_is_reclaimed_and_finished(env) -> None:
    crashed = env.make_worker("crashed")
    await crashed.ensure_group()
    s, digest = await make_task(env)
    await xadd(env, s, digest)
    entry_id = await crash_after_reading(env, "crashed")  # 读了，但没处理没确认
    assert await pending_count(env) == 1
    assert await status(env, s) == "PENDING"

    await asyncio.sleep(0.15)  # 超过空闲阈值
    survivor = env.make_worker("survivor", reclaim_min_idle_ms=100)
    assert await survivor.reclaim() == 1

    assert await status(env, s) == "SUCCEEDED"
    assert await pending_count(env) == 0
    owner = await env.redis.xpending_range(STREAM, GROUP, "-", "+", 10)
    assert owner == []  # 处理完已确认，不再挂在任何消费者名下
    assert entry_id  # 确实是同一条消息


async def test_message_still_within_idle_threshold_is_not_stolen(env) -> None:
    # 另一个 Worker 可能还在处理这条消息（比如一份很大的文档）：没超时就不能抢
    slow = env.make_worker("slow")
    await slow.ensure_group()
    s, digest = await make_task(env)
    await xadd(env, s, digest)
    await crash_after_reading(env, "slow")

    other = env.make_worker("other", reclaim_min_idle_ms=60_000)  # 要求空闲 60 秒
    assert await other.reclaim() == 0
    assert await status(env, s) == "PENDING"  # 没被动
    assert await pending_count(env) == 1  # 仍挂在原消费者名下


async def test_reclaimed_message_for_a_finished_task_is_just_acknowledged(env) -> None:
    # 处理完成、确认之前崩溃：任务已是终态。重新认领后只应该确认，不能再处理一遍
    crashed = env.make_worker("crashed")
    await crashed.ensure_group()
    s, digest = await make_task(env)
    await xadd(env, s, digest)
    await crash_after_reading(env, "crashed")
    done = env.make_worker("done")
    # 模拟：处理已经完成（任务 SUCCEEDED），只是确认没发出去
    s_msg = {"taskId": str(s.task_id)}
    await done.handle("0-1", s_msg)
    assert await status(env, s) == "SUCCEEDED"
    embedder = FakeEmbedder()

    await asyncio.sleep(0.15)
    survivor = env.make_worker("survivor", reclaim_min_idle_ms=100, embedder=embedder)
    await survivor.reclaim()

    assert embedder.calls == []  # 没有重复向量化
    assert await pending_count(env) == 0
    assert (
        await fetch_one(env.pool, "SELECT attempts FROM ingest_task WHERE id=%s", (s.task_id,))
    )[0] == 1


async def test_reclaim_loops_until_all_idle_messages_are_taken(env) -> None:
    crashed = env.make_worker("crashed")
    await crashed.ensure_group()
    tasks = []
    for i in range(25):  # 超过 reclaim 每批 10 条的数量，验证翻页
        s, digest = await make_task(
            env, f"{i}.md", MD + f"\n第{i}段。".encode(), username=f"u{i}", kb_name=f"kb{i}"
        )
        tasks.append(s)
        await xadd(env, s, digest)
    for _ in range(25):
        await crash_after_reading(env, "crashed")
    assert await pending_count(env) == 25

    await asyncio.sleep(0.15)
    handled = await env.make_worker("survivor", reclaim_min_idle_ms=100).reclaim()

    assert handled == 25
    assert [await status(env, s) for s in tasks] == ["SUCCEEDED"] * 25
    assert await pending_count(env) == 0


async def test_message_deleted_from_the_stream_but_still_pending_is_cleaned_up(env) -> None:
    # 消息被 XDEL/XTRIM 之后，待处理列表里还留着条目：回收时不能卡住或报错，也不能留下垃圾。
    # 清理由 Redis 7 的 XAUTOCLAIM 自己完成（实测过）；这个测试守的是整体结果，
    # 同时也是 Redis 升级或换成别的实现时的回归检查
    worker = env.make_worker("crashed")
    await worker.ensure_group()
    s, digest = await make_task(env)
    entry_id = await xadd(env, s, digest)
    await crash_after_reading(env, "crashed")
    await env.redis.xdel(STREAM, entry_id)
    assert await pending_count(env) == 1

    await asyncio.sleep(0.15)
    assert await env.make_worker("survivor", reclaim_min_idle_ms=100).reclaim() == 0
    assert await pending_count(env) == 0
    assert await status(env, s) == "PENDING"  # 消息没了，任务没有被处理（补偿投递会重新发）


async def test_run_loop_reclaims_on_startup(env) -> None:
    # 5.6：Worker 启动时就回收一次，不必等一分钟
    crashed = env.make_worker("crashed")
    await crashed.ensure_group()
    s, digest = await make_task(env)
    await xadd(env, s, digest)
    await crash_after_reading(env, "crashed")
    await asyncio.sleep(0.15)

    import app.ingest.worker as module

    module.READ_BLOCK_MS = 100
    try:
        survivor = env.make_worker("survivor", reclaim_min_idle_ms=100)
        await survivor.ensure_group()
        await survivor.run_once()  # 第一轮：_last_reclaim 为 0，必然先回收
    finally:
        module.READ_BLOCK_MS = 5000
    assert await status(env, s) == "SUCCEEDED"


# ===========================================================================
# 运行循环与停止
# ===========================================================================


async def test_run_processes_messages_until_stopped(env) -> None:
    import app.ingest.worker as module

    module.READ_BLOCK_MS = 100
    try:
        worker = env.make_worker()
        runner = asyncio.create_task(worker.run())
        await asyncio.sleep(0.2)  # 组建好之后才有消息进来，验证"一直在监听"
        s, digest = await make_task(env)
        await xadd(env, s, digest)

        for _ in range(50):
            if await status(env, s) == "SUCCEEDED":
                break
            await asyncio.sleep(0.1)
        assert await status(env, s) == "SUCCEEDED"

        worker.stop()
        await asyncio.wait_for(runner, timeout=5)  # 停止请求之后循环自行退出
    finally:
        module.READ_BLOCK_MS = 5000


async def test_run_survives_redis_errors_and_resumes(env, monkeypatch) -> None:
    from redis.exceptions import ConnectionError as RedisConnectionError

    import app.ingest.worker as module

    module.READ_BLOCK_MS = 100
    worker = env.make_worker()
    real = worker.run_once
    calls = {"n": 0}

    async def flaky():
        calls["n"] += 1
        if calls["n"] <= 2:
            raise RedisConnectionError("连接断开")  # 前两次模拟 Redis 暂时不可用
        return await real()

    worker.run_once = flaky

    async def fast_sleep(_):  # 退避等待不真的等
        return None

    monkeypatch.setattr(module.asyncio, "sleep", fast_sleep)
    try:
        s, digest = await make_task(env)
        runner = asyncio.create_task(worker.run())
        await asyncio.sleep(0)
        await xadd(env, s, digest)
        for _ in range(100):
            if await status(env, s) == "SUCCEEDED":
                break
            await asyncio.sleep(0)
            await real_sleep(0.05)
        assert await status(env, s) == "SUCCEEDED"  # 恢复之后继续正常工作
        assert calls["n"] >= 3
        worker.stop()
        await asyncio.wait_for(runner, timeout=5)
    finally:
        module.READ_BLOCK_MS = 5000


real_sleep = asyncio.sleep


async def test_delete_actions_flow_through_the_stream(env) -> None:
    worker = env.make_worker()
    await worker.ensure_group()
    s, digest = await make_task(env)
    await xadd(env, s, digest)
    await worker.run_once()
    assert (await fetch_one(env.pool, "SELECT count(*) FROM chunk WHERE doc_id=%s", (s.doc_id,)))[
        0
    ] == 1

    t = await insert_task(env.pool, action="delete_doc", kb_id=s.kb_id, doc_id=s.doc_id)
    await env.redis.xadd(
        STREAM,
        {
            "taskId": str(t),
            "action": "delete_doc",
            "docId": str(s.doc_id),
            "kbId": "",
            "filePath": "",
            "fileHash": "",
        },
    )
    await worker.run_once()

    assert (await fetch_one(env.pool, "SELECT count(*) FROM chunk WHERE doc_id=%s", (s.doc_id,)))[
        0
    ] == 0
    assert await pending_count(env) == 0


async def test_run_survives_database_outages_and_the_message_is_not_lost(env, monkeypatch) -> None:
    # Postgres 暂时不可用（重启、连接池耗尽）时，Worker 不能崩溃退出：消息没有被确认，
    # 数据库恢复后应当接着处理。只对 Redis 做退避、漏了数据库，是容易写出来的缺陷
    from psycopg import OperationalError

    import app.ingest.worker as module

    module.READ_BLOCK_MS = 100
    worker = env.make_worker()
    original_claim = env.repo.claim_task
    outage = {"remaining": 2}

    async def flaky_claim(*args, **kwargs):
        if outage["remaining"] > 0:
            outage["remaining"] -= 1
            raise OperationalError("数据库连接断开")
        return await original_claim(*args, **kwargs)

    env.repo.claim_task = flaky_claim
    real_sleep = asyncio.sleep

    async def fast_sleep(_):  # 退避等待不真的等
        await real_sleep(0)

    monkeypatch.setattr(module.asyncio, "sleep", fast_sleep)
    try:
        s, digest = await make_task(env)
        runner = asyncio.create_task(worker.run())
        await real_sleep(0.1)
        await xadd(env, s, digest)
        for _ in range(100):
            if await status(env, s) == "SUCCEEDED":
                break
            await real_sleep(0.05)

        assert not runner.done(), "Worker 在数据库故障时崩溃退出了"
        assert await status(env, s) == "SUCCEEDED"  # 故障期间那条消息没有丢，恢复后被处理
        assert await pending_count(env) == 0
        worker.stop()
        await asyncio.wait_for(runner, timeout=5)
    finally:
        module.READ_BLOCK_MS = 5000


async def test_run_does_not_swallow_programming_errors(env, monkeypatch) -> None:
    # 与上面的故障退避相对：SQL 写错了、约束违反这类是代码缺陷，不能被"暂时性故障"的重试吞掉，
    # 否则会无限重试并刷日志，问题永远不被发现
    from psycopg.errors import UndefinedTable

    import app.ingest.worker as module

    module.READ_BLOCK_MS = 100
    worker = env.make_worker()

    async def broken_claim(*args, **kwargs):
        raise UndefinedTable('relation "ingest_task" does not exist')

    env.repo.claim_task = broken_claim
    try:
        s, digest = await make_task(env)
        await worker.ensure_group()
        await xadd(env, s, digest)
        with pytest.raises(UndefinedTable):
            await asyncio.wait_for(worker.run(), timeout=10)  # 应当崩溃退出而不是一直重试
        assert await pending_count(env) == 1  # 消息没有被确认，不会丢
    finally:
        module.READ_BLOCK_MS = 5000


async def test_deleted_message_in_own_pending_list_is_cleaned_up_after_an_outage(env) -> None:
    # 故障恢复时读自己的待处理列表。已被 XDEL 的消息在这里返回的是 (id, {})，不是 None（实测）：
    # 它会作为"格式错误的消息"被确认丢弃，不能卡住后面的消息
    import app.ingest.worker as module

    module.READ_BLOCK_MS = 100
    try:
        worker = env.make_worker()
        await worker.ensure_group()
        gone, d1 = await make_task(
            env, "gone.md", MD + "第一份。".encode(), username="u1", kb_name="k1"
        )
        kept, d2 = await make_task(
            env, "kept.md", MD + "第二份。".encode(), username="u2", kb_name="k2"
        )
        gone_id = await xadd(env, gone, d1)
        await xadd(env, kept, d2)
        await env.redis.xreadgroup(GROUP, "w1", {STREAM: ">"}, count=2)  # 两条都读了、没处理
        await env.redis.xdel(STREAM, gone_id)  # 其中一条在恢复前被删了
        assert await pending_count(env) == 2

        worker._recover_own_pending = True  # 模拟：刚经历过一次依赖故障
        await worker.run_once()

        assert await status(env, kept) == "SUCCEEDED"  # 后面的消息没有被卡住
        assert await status(env, gone) == "PENDING"  # 被删的那条没有处理，等补偿投递
        assert await pending_count(env) == 0  # 两条都不再留在待处理列表里
        assert worker._recover_own_pending is False  # 补处理完成，回到正常读取
    finally:
        module.READ_BLOCK_MS = 5000


# ===========================================================================
# 停止要及时：docker stop 默认只等 10 秒就强杀
# ===========================================================================


async def test_stop_interrupts_an_idle_blocking_read_promptly(env) -> None:
    # stop() 只设标志的话，主循环要等当前的 XREADGROUP BLOCK（最长 5 秒）自然超时才会醒来，
    # 实测收到 SIGTERM 后要 10 秒才退出，而 docker stop 10 秒后就强杀：优雅退出形同虚设
    worker = env.make_worker()
    runner = asyncio.create_task(worker.run())
    await asyncio.sleep(0.5)  # 让它进入阻塞读取（真实的 5 秒 BLOCK）

    started = asyncio.get_event_loop().time()
    worker.stop()
    await asyncio.wait_for(runner, timeout=5)
    elapsed = asyncio.get_event_loop().time() - started

    assert elapsed < 1.0, f"空闲时停止用了 {elapsed:.1f} 秒，应当立即响应"


async def test_stop_does_not_interrupt_a_message_being_processed(env) -> None:
    # 与上面相反：正在处理的消息不能被打断，否则会在半途中断（比如向量化到一半），
    # 虽然不会丢数据，但白白浪费一次模型调用并推高 attempts。要等它处理完再退出
    gate = asyncio.Event()

    class SlowEmbedder(FakeEmbedder):
        async def embed(self, texts):
            gate.set()  # 通知测试：已经进入处理中
            await asyncio.sleep(0.6)
            return await super().embed(texts)

    worker = env.make_worker(embedder=SlowEmbedder())
    runner = asyncio.create_task(worker.run())
    s, digest = await make_task(env)
    await asyncio.sleep(0.3)
    await xadd(env, s, digest)
    await asyncio.wait_for(gate.wait(), timeout=5)

    worker.stop()  # 处理进行到一半时请求停止
    await asyncio.wait_for(runner, timeout=10)

    assert await status(env, s) == "SUCCEEDED"  # 这条消息被完整处理，没有被打断
    assert await pending_count(env) == 0


async def test_stop_before_the_read_task_starts_leaves_no_unawaited_coroutine(env) -> None:
    """SIGTERM 恰好落在"读取任务已创建、尚未开始执行"的间隙里（redis-py 的 xreadgroup 返回的是
    一个包装协程，里面已经创建了内层的 execute_command 协程）：取消一个没开始的任务，
    内层协程永远没有被 await，退出时出现 RuntimeWarning（真实进程里约 15% 的概率）。"""
    import gc
    import warnings

    worker = env.make_worker()
    await worker.ensure_group()
    worker._last_reclaim = time.monotonic()  # 跳过回收：run_once 在第一个 await 之前就创建读取任务

    with warnings.catch_warnings(record=True) as caught:
        warnings.simplefilter("always")
        task = asyncio.create_task(worker.run_once())
        await asyncio.sleep(0)  # run_once 执行到 await：读取任务已创建，但第一步还排在队列里
        assert worker._reading is not None
        assert not worker._reading.done()
        worker.stop()  # 此刻取消的是一个还没开始的任务
        assert await task == 0
        gc.collect()

    unawaited = [str(w.message) for w in caught if "never awaited" in str(w.message)]
    assert unawaited == []


@pytest.mark.parametrize("configured", [True, False])
async def test_worker_passes_the_noise_cleaning_switch_to_the_pipeline(
    env, monkeypatch, configured: bool
) -> None:
    from app.ingest import worker as worker_module

    seen: list[bool] = []
    real = worker_module.build_chunk_rows

    async def spy(*args, **kwargs):
        seen.append(kwargs["clean_noise"])
        return await real(*args, **kwargs)

    monkeypatch.setattr(worker_module, "build_chunk_rows", spy)
    env.settings = env.settings.model_copy(update={"ingest_clean_noise": configured})
    s, digest = await make_task(env)
    await xadd(env, s, digest)
    worker = env.make_worker(settings=env.settings)
    await worker.ensure_group()

    await worker.run_once()

    assert seen == [configured]
