package com.implmind.server.chat.service;

import com.implmind.server.chat.service.SseEventReader.Event;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.time.Duration;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 一次进行中的 Python 问答流，带两道期限（ADR 0013）：第一个事件必须在首 token 期限内到达，整个流必须在总期限内结束。
 *
 * <p>到期的做法是由定时器线程关闭底层输入流：正在阻塞的 {@link #next()} 立刻抛出异常，调用方看到"是被定时器中止的"，按超时处理。
 */
public final class AiStream implements Closeable {

  private final InputStream in;
  private final SseEventReader reader;
  private final AtomicBoolean timedOut = new AtomicBoolean();
  private final ScheduledFuture<?> firstTokenTimer;
  private final ScheduledFuture<?> totalTimer;

  AiStream(
      InputStream in,
      int maxEventBytes,
      ScheduledExecutorService timers,
      Duration firstTokenRemaining,
      Duration totalRemaining) {
    this.in = in;
    this.reader = new SseEventReader(in, maxEventBytes);
    this.firstTokenTimer =
        timers.schedule(this::expire, firstTokenRemaining.toNanos(), TimeUnit.NANOSECONDS);
    this.totalTimer = timers.schedule(this::expire, totalRemaining.toNanos(), TimeUnit.NANOSECONDS);
  }

  /**
   * 下一个事件；流正常结束返回 null（调用方要判断它之前有没有收到 done 或 error）。
   *
   * @throws AiCallException 读取失败：被期限中止是 TIMEOUT，其余（连接断开、事件太大）是 UNAVAILABLE
   */
  public Event next() throws AiCallException {
    try {
      Event event = reader.next();
      // 收到了第一个事件，首 token 期限的使命完成
      firstTokenTimer.cancel(false);
      return event;
    } catch (IOException e) {
      throw new AiCallException(
          timedOut.get() ? AiCallException.Kind.TIMEOUT : AiCallException.Kind.UNAVAILABLE);
    }
  }

  /** 取消定时器并关闭连接。关闭连接会让 Python 一侧感知到断开，停止调用大模型。重复调用无害。 */
  @Override
  public void close() {
    firstTokenTimer.cancel(false);
    totalTimer.cancel(false);
    closeQuietly();
  }

  private void expire() {
    timedOut.set(true);
    closeQuietly();
  }

  private void closeQuietly() {
    try {
      in.close();
    } catch (IOException e) {
      // 已经在中止了，关闭失败没有可做的
    }
  }
}
