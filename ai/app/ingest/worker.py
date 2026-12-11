"""入库 Worker：消费 Redis Stream，处理 index / reindex / delete_doc / delete_kb。

对应 ARCHITECTURE.md 5.6。

可靠性设计：
- 认领：先条件更新任务行（status IN PENDING/PROCESSING 且 attempts < 上限），没有行被更新就直接 XACK
  跳过。重复投递、崩溃后重新认领、多个 Worker 并发，都由这一步在数据库层面裁决。
- 重试：同一任务最多处理 INGEST_MAX_ATTEMPTS 次（含首次），两次失败之间依次等待 5 秒、30 秒。
  文件本身有问题（损坏、加密、扫描件、路径非法）这类重试也不会成功的错误直接失败，不等待。
- 幂等：index/reindex 在一个事务里先删旧 chunk 再写新 chunk；删除类任务重复执行没有副作用。
- 崩溃恢复：启动时以及每分钟，用 XAUTOCLAIM 回收超过 10 分钟未确认的消息。
- 只有任务到达终态（成功、失败、确认跳过）才 XACK。如果连"写失败状态"都出了异常（如数据库不可用），
  不确认，让消息留在待处理列表，等重新认领后再处理；attempts 上限保证不会无限循环。

可信边界：消息只提供 taskId。doc_id、kb_id、action、文件路径、文件哈希都以数据库为准，
消息里的同名字段只用来核对，不一致就判定任务失败。Redis 是共享的，不信任消息内容。
"""

import asyncio
import logging
import time
import uuid
from collections.abc import Awaitable, Callable
from dataclasses import dataclass

import redis.asyncio as aioredis
from psycopg import OperationalError
from redis.exceptions import AuthenticationError, RedisError, ResponseError

from app.core.config import Settings
from app.core.logging import trace_id_var
from app.ingest.errors import ConfigurationError, PermanentIngestError, RetryableIngestError
from app.ingest.files import read_verified, resolve_upload_path
from app.ingest.pipeline import Embedder, build_chunk_rows
from app.ingest.repository import IngestRepository, TaskInfo

logger = logging.getLogger(__name__)

ACTIONS = {"index", "reindex", "delete_doc", "delete_kb"}
# 两次失败之间的等待：第 1 次失败后等 5 秒，第 2 次失败后等 30 秒（5.6）
DEFAULT_RETRY_DELAYS = (5.0, 30.0)
# 超过这么久没有确认的消息，视为所属 Worker 已崩溃，由其他 Worker 回收（5.6）
RECLAIM_MIN_IDLE_MS = 10 * 60 * 1000
RECLAIM_INTERVAL_SECONDS = 60.0
READ_BLOCK_MS = 5000

Sleep = Callable[[float], Awaitable[None]]


@dataclass(frozen=True)
class Message:
    entry_id: str
    task_id: int
    # 以下是消息里携带的值，只用于和数据库核对，不作为处理依据
    action: str | None
    doc_id: int | None
    kb_id: int | None
    file_path: str | None
    file_hash: str | None


def parse_message(entry_id: str, fields: dict[str, str]) -> Message | None:
    """解析 Stream 消息；任务编号不是正整数则返回 None（无法定位任务）。"""

    def to_int(value: str | None) -> int | None:
        try:
            number = int(value) if value not in (None, "") else None
        except (TypeError, ValueError):
            return None
        return number if number is not None and number > 0 else None

    task_id = to_int(fields.get("taskId"))
    if task_id is None:
        return None
    return Message(
        entry_id=entry_id,
        task_id=task_id,
        action=fields.get("action") or None,
        doc_id=to_int(fields.get("docId")),
        kb_id=to_int(fields.get("kbId")),
        file_path=fields.get("filePath") or None,
        file_hash=fields.get("fileHash") or None,
    )


class IngestWorker:
    def __init__(
        self,
        *,
        settings: Settings,
        redis: aioredis.Redis,
        repository: IngestRepository,
        embedder: Embedder,
        consumer_name: str | None = None,
        retry_delays: tuple[float, ...] = DEFAULT_RETRY_DELAYS,
        reclaim_min_idle_ms: int = RECLAIM_MIN_IDLE_MS,
        sleep: Sleep = asyncio.sleep,
    ) -> None:
        self._settings = settings
        self._redis = redis
        self._repo = repository
        self._embedder = embedder
        self._consumer = consumer_name or f"worker-{uuid.uuid4().hex[:8]}"
        self._retry_delays = retry_delays
        self._reclaim_min_idle_ms = reclaim_min_idle_ms
        self._sleep = sleep
        self._stream = settings.ingest_stream
        self._group = settings.ingest_consumer_group
        self._max_attempts = settings.ingest_max_attempts
        self._stopping = False
        self._last_reclaim = 0.0
        self._recover_own_pending = False
        # 正在等待新消息的读取：stop() 可以打断它，但打断不了 handle()
        self._reading: asyncio.Future | None = None

    # ------------------------------------------------------------------
    # 生命周期
    # ------------------------------------------------------------------

    def stop(self) -> None:
        """请求停止（用于 SIGTERM）。

        - 空闲时（阻塞等待新消息）：立即打断等待并退出。docker stop 默认只等 10 秒就强杀，
          如果要等当前的 XREADGROUP BLOCK 自然超时（最长 5 秒，实测叠加后接近 10 秒），
          优雅退出就形同虚设。
        - 正在处理消息时：不打断，处理完再退出。打断到一半（比如向量化中途）会白白浪费一次
          模型调用并推高 attempts。处理超过 docker 的宽限期被强杀时，消息保持未确认，
          由其他 Worker 在 10 分钟后回收，这是设计内的行为。
        """
        self._stopping = True
        if self._reading is not None:
            self._reading.cancel()

    async def ensure_group(self) -> None:
        # 起点用 "0" 而不是 "$"：Java 可能在任何 Worker 启动之前就已经投递了消息，
        # 用 "$" 会漏掉它们。重复处理由认领步骤保证安全，所以从头读是安全的
        try:
            await self._redis.xgroup_create(self._stream, self._group, id="0", mkstream=True)
        except ResponseError as exc:
            if "BUSYGROUP" not in str(exc):
                raise  # 组已存在是正常情况；其他错误要暴露

    async def run(self) -> None:
        try:
            await self.ensure_group()
        except AuthenticationError as exc:
            raise ConfigurationError("Redis 认证失败，请检查 REDIS_PASSWORD") from exc
        backoff = 1.0
        logger.info(
            "Worker 启动：stream=%s group=%s consumer=%s", self._stream, self._group, self._consumer
        )
        while not self._stopping:
            try:
                await self.run_once()
                backoff = 1.0
            except AuthenticationError as exc:
                # 运行中密码被改掉了：重试没有意义，按配置错误退出，让编排层重启并暴露问题
                raise ConfigurationError("Redis 认证失败，请检查 REDIS_PASSWORD") from exc
            except (RedisError, OperationalError, OSError) as exc:
                # Redis 或 Postgres 暂时不可用（重启、网络抖动、连接池耗尽）不应让进程退出：
                # 消息没有被确认，退避后重试即可，由编排层的健康检查判断是否长期异常。
                #
                # 只捕获 OperationalError，不捕获 psycopg.Error 整体：连接池的 PoolTimeout、
                # PoolClosed 本身就是它的子类，而 ProgrammingError（SQL 写错了）、
                # IntegrityError（约束违反）是代码缺陷，无限退避重试只会掩盖问题，
                # 应当让进程崩溃暴露出来
                logger.warning("依赖暂时不可用（%s），%.0f 秒后重试", type(exc).__name__, backoff)
                # 故障时手头那条消息已经被读取（进入本消费者的待处理列表）但没有确认。
                # XREADGROUP 的 ">" 只读新消息，不会再投递它；不补处理的话要等 10 分钟后被
                # XAUTOCLAIM 回收。它本来就属于这个消费者，恢复后应当马上接着处理
                self._recover_own_pending = True
                await asyncio.sleep(backoff)
                backoff = min(backoff * 2, 30.0)
        logger.info("Worker 已停止")

    async def run_once(self) -> int:
        """做一轮：必要时回收超时消息，然后读取并处理新消息。返回本轮处理的消息数。"""
        handled = 0
        if time.monotonic() - self._last_reclaim >= RECLAIM_INTERVAL_SECONDS:
            handled += await self.reclaim()
            self._last_reclaim = time.monotonic()

        if self._recover_own_pending:
            handled += await self._process_own_pending()

        if self._stopping:
            return handled

        # 只有"等待新消息"这一步可以被 stop() 打断；handle() 不在被取消的范围内
        self._reading = asyncio.ensure_future(self._read_new())
        try:
            response = await self._reading
        except asyncio.CancelledError:
            if not self._stopping:
                raise  # 不是 stop() 取消的，是外部在取消我们：继续向上传递
            # 取消的一刹那，服务端可能已经把消息投递给了本消费者、客户端还没读到。它留在待处理列表里
            # 不会丢，这里补处理一次自己的待处理消息，免得它要等 10 分钟后才被别人回收
            return handled + await self._process_own_pending()
        finally:
            self._reading = None

        for _stream, entries in response or []:
            for entry_id, fields in entries:
                await self.handle(entry_id, fields)
                handled += 1
        return handled

    async def _read_new(self):
        """阻塞等待新消息。单独成一个协程，是为了让 Redis 命令的协程在任务**开始执行之后**才被创建。

        redis-py 的 xreadgroup() 调用时就会创建内部的 execute_command 协程。如果把它直接交给
        ensure_future，SIGTERM 恰好落在"任务已创建、第一步还没执行"的间隙时，取消一个没开始的
        任务，内部协程永远不会被 await，退出时出现 RuntimeWarning
        （回归测试：tests/test_ingest_worker_redis.py）。
        """
        return await self._redis.xreadgroup(
            self._group, self._consumer, {self._stream: ">"}, count=1, block=READ_BLOCK_MS
        )

    async def _process_own_pending(self) -> int:
        """处理本消费者已经投递但还没确认的消息（起点 "0" 读的就是它们）。

        处理过程中如果又发生故障，异常照常冒泡，标志保持置位，下一轮继续，不会丢。
        """
        handled = 0
        while True:
            response = await self._redis.xreadgroup(
                self._group, self._consumer, {self._stream: "0"}, count=10
            )
            entries = [e for _stream, items in (response or []) for e in items]
            if not entries:
                self._recover_own_pending = False
                return handled
            # 已被 XDEL/XTRIM 删掉的消息，这里返回的是 (id, {})（实测，不是 None）：
            # handle() 里没有 taskId 的消息会被确认并丢弃，所以它们同样被清理掉了
            for entry_id, fields in entries:
                await self.handle(entry_id, fields)
                handled += 1

    async def reclaim(self) -> int:
        """回收超过 min_idle 未确认的消息（崩溃的 Worker 留下的），并处理它们。"""
        handled, cursor = 0, "0-0"
        while True:
            result = await self._redis.xautoclaim(
                self._stream,
                self._group,
                self._consumer,
                min_idle_time=self._reclaim_min_idle_ms,
                start_id=cursor,
                count=10,
            )
            # Redis 7+ 的返回值是 (下一个游标, 认领到的条目, 已删除的条目 ID)。
            # 已被 XDEL/XTRIM 删掉的消息，Redis 会自己从待处理列表里清掉，只在第三项里报告，
            # 不会作为空条目返回给我们。（Redis 6.2 才会返回空条目；
            # 项目要求 Redis 7+，见 ARCHITECTURE.md 2.1 节组件清单）
            cursor, entries = result[0], result[1]
            for entry_id, fields in entries:
                logger.warning("回收未确认的消息：%s", entry_id)
                await self.handle(entry_id, fields)
                handled += 1
            if cursor in ("0-0", b"0-0"):
                return handled

    # ------------------------------------------------------------------
    # 单条消息
    # ------------------------------------------------------------------

    async def handle(self, entry_id: str, fields: dict[str, str]) -> None:
        message = parse_message(entry_id, fields)
        if message is None:
            # 没有可用的 taskId：无法定位任务，留着只会被反复投递
            logger.error("丢弃格式错误的消息 %s（缺少有效的 taskId）", entry_id)
            await self._ack(entry_id)
            return

        token = trace_id_var.set(f"task{message.task_id}")
        try:
            if await self._process(message):
                await self._ack(entry_id)
        finally:
            trace_id_var.reset(token)

    async def _process(self, message: Message) -> bool:
        """处理一个任务，包含重试。返回 True 表示任务已到达终态、可以确认消息。"""
        for _ in range(self._max_attempts):
            task = await self._repo.claim_task(message.task_id, self._max_attempts)
            if task is None:
                return await self._close_out(message.task_id)

            try:
                logger.info("开始处理 action=%s 第 %d 次", task.action, task.attempts)
                await self._execute(task, message)
                logger.info("处理完成")
                return True
            except PermanentIngestError as exc:
                logger.warning("永久失败，不再重试：%s", exc)
                return await self._give_up(task, str(exc))
            except RetryableIngestError as exc:
                error = str(exc)
            except Exception as exc:  # noqa: BLE001  未预期的异常按可重试处理，到上限后失败
                logger.exception("未预期的异常")
                error = f"内部错误（{type(exc).__name__}）"

            if task.attempts >= self._max_attempts:
                logger.error("重试 %d 次后仍失败：%s", task.attempts, error)
                return await self._give_up(task, f"{error}（已重试 {task.attempts} 次）")

            delay = self._retry_delays[min(task.attempts - 1, len(self._retry_delays) - 1)]
            logger.warning("第 %d 次失败：%s；%.0f 秒后重试", task.attempts, error, delay)
            await self._sleep(delay)

        # 循环正常结束说明认领一直成功但没有走到终态，不应该发生
        logger.error("重试循环结束但任务没有到达终态")
        return False

    async def _close_out(self, task_id: int) -> bool:
        """认领不到任务：已经完成，或次数用尽。次数用尽却还停在 PROCESSING 的要收尾（5.6）。

        收尾时数据库出错则不确认消息，留给下一次回收。
        """
        try:
            closed = await self._repo.fail_exhausted(
                task_id, self._max_attempts, self._reclaim_min_idle_ms / 1000
            )
        except Exception:  # noqa: BLE001
            logger.exception("收尾次数用尽的任务时出错，保留消息等待重新认领")
            return False
        if closed:
            logger.error("任务处理多次中断，次数已用尽，标记为失败")
        else:
            logger.info("任务已完成或次数用尽，跳过")
        return True

    async def _give_up(self, task: TaskInfo, error: str) -> bool:
        """把任务（以及 index/reindex 的文档）标记为 FAILED。写失败状态本身出错时不确认消息。"""
        doc_id = task.doc_id if task.action in ("index", "reindex") else None
        try:
            await self._repo.fail(task_id=task.id, doc_id=doc_id, error_msg=error)
            return True
        except Exception:  # noqa: BLE001
            logger.exception("写入失败状态时出错，保留消息等待重新认领")
            return False

    # ------------------------------------------------------------------
    # 按 action 分发
    # ------------------------------------------------------------------

    async def _execute(self, task: TaskInfo, message: Message) -> None:
        if task.action not in ACTIONS:
            raise PermanentIngestError(f"不支持的任务类型：{task.action[:20]}")
        self._check_message_matches_task(task, message)

        if task.action == "delete_kb":
            deleted = await self._repo.delete_kb_chunks(task_id=task.id, kb_id=task.kb_id)
            logger.info("已删除知识库 %d 的 %d 个 chunk", task.kb_id, deleted)
            return
        if task.doc_id is None:
            raise PermanentIngestError("任务缺少文档编号")
        if task.action == "delete_doc":
            deleted = await self._repo.delete_doc_chunks(task_id=task.id, doc_id=task.doc_id)
            logger.info("已删除文档 %d 的 %d 个 chunk", task.doc_id, deleted)
            return
        await self._index(task, message)

    @staticmethod
    def _check_message_matches_task(task: TaskInfo, message: Message) -> None:
        """消息里的同名字段必须与数据库一致。不一致说明消息被伪造或 Java 侧有缺陷，不能继续处理。"""
        if message.action is not None and message.action != task.action:
            raise PermanentIngestError("任务消息与数据库记录不一致（action）")
        if message.doc_id is not None and message.doc_id != task.doc_id:
            raise PermanentIngestError("任务消息与数据库记录不一致（docId）")
        if message.kb_id is not None and message.kb_id != task.kb_id:
            raise PermanentIngestError("任务消息与数据库记录不一致（kbId）")

    async def _index(self, task: TaskInfo, message: Message) -> None:
        document = await self._repo.load_document(task.doc_id)
        if document is None or document.deleted:
            raise PermanentIngestError("文档不存在或已被删除")
        if document.kb_id != task.kb_id:
            raise PermanentIngestError("任务与文档所属的知识库不一致")
        if not await self._repo.start_document(task.doc_id):
            # 任务可认领、文档却不在 PENDING/PROCESSING：状态已不一致（例如已处理完成），不去覆盖它
            raise PermanentIngestError("文档当前状态不允许入库")

        # 消息里携带的文件路径和哈希必须与数据库登记的一致；以数据库为准，不一致说明消息不可信
        if message.file_path is not None and message.file_path != document.storage_path:
            raise PermanentIngestError("任务消息与数据库记录不一致（filePath）")
        if (
            message.file_hash is not None
            and message.file_hash.lower() != document.file_hash.lower()
        ):
            raise PermanentIngestError("任务消息与数据库记录不一致（fileHash）")

        path = resolve_upload_path(self._settings.upload_dir, document.storage_path)
        data = await asyncio.to_thread(
            read_verified,
            path,
            expected_sha256=document.file_hash,
            max_bytes=self._settings.upload_max_size_mb * 1024 * 1024,
        )
        rows = await build_chunk_rows(
            data,
            file_type=document.file_type,
            file_name=document.file_name,
            embedder=self._embedder,
            chunk_size=self._settings.chunk_size,
            chunk_overlap=self._settings.chunk_overlap,
            clean_noise=self._settings.ingest_clean_noise,
        )
        written = await self._repo.replace_chunks(
            task_id=task.id, doc_id=task.doc_id, kb_id=task.kb_id, rows=rows
        )
        if not written:
            # 守卫拒绝：文档已不在 PROCESSING（例如另一个 Worker 先完成了）。数据没有被改动
            logger.warning("文档状态已变化，放弃写入")
            raise PermanentIngestError("文档状态已变化，本次结果未写入")
        logger.info("已写入 %d 个 chunk", len(rows))

    async def _ack(self, entry_id: str) -> None:
        await self._redis.xack(self._stream, self._group, entry_id)
