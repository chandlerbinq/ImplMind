package com.implmind.server.chat.service;

import com.implmind.server.chat.AiProperties;
import com.implmind.server.chat.ChatProperties;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.io.InputStream;
import java.net.ProxySelector;
import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 调用 Python 的 {@code /internal/chat}（ARCHITECTURE.md 5.4，决定见 docs/adr/0013）。
 *
 * <p>用 JDK 自带的 {@link HttpClient}：强制 HTTP/1.1（JDK 默认对明文 HTTP 先尝试升级到 h2c，Uvicorn 不支持）；不跟随重定向（{@code
 * X-Internal-Token} 不能被带到别处）；不走代理（内部流量）。读取在虚拟线程里阻塞完成。
 */
@Component
public class AiChatClient {

  private static final Logger log = LoggerFactory.getLogger(AiChatClient.class);

  /** 单个事件的大小上限。最大的是 citations：最多 5 份资料，每份是一个切片的全文。 */
  static final int MAX_EVENT_BYTES = 1024 * 1024;

  private final AiProperties ai;
  private final ChatProperties chat;
  private final HttpClient http;
  private final ScheduledThreadPoolExecutor timers;

  public AiChatClient(AiProperties ai, ChatProperties chat) {
    this.ai = ai;
    this.chat = chat;
    this.http =
        HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .followRedirects(HttpClient.Redirect.NEVER)
            .proxy(ProxySelector.of(null))
            .connectTimeout(ai.connectTimeout())
            .build();
    this.timers =
        new ScheduledThreadPoolExecutor(
            1,
            runnable -> {
              Thread thread = new Thread(runnable, "ai-chat-timer");
              thread.setDaemon(true);
              return thread;
            });
    // 取消的定时任务立刻从队列里移除，否则每次问答都会在队列里留一个 60 秒后才消失的空任务
    this.timers.setRemoveOnCancelPolicy(true);
  }

  /**
   * 发出请求并等待响应头。
   *
   * @param requestJson 请求体（{@code {query, kbIds, history}}）
   * @param traceId 透传给 Python 的链路标识，可以为 null
   * @throws AiCallException 连不上、超时、返回非 200 或响应类型不对
   */
  public AiStream open(String requestJson, String traceId) throws AiCallException {
    long startedAt = System.nanoTime();
    HttpRequest.Builder builder =
        HttpRequest.newBuilder(ai.endpoint("/internal/chat"))
            // 只覆盖"等响应头"这一段；之后的首 token 和总期限由 AiStream 的定时器负责
            .timeout(chat.firstTokenTimeout())
            .header("Content-Type", "application/json")
            .header("Accept", "text/event-stream")
            .header("X-Internal-Token", ai.internalToken())
            .POST(BodyPublishers.ofString(requestJson));
    if (traceId != null) {
      builder.header("X-Trace-Id", traceId);
    }

    HttpResponse<InputStream> response;
    try {
      response = http.send(builder.build(), BodyHandlers.ofInputStream());
    } catch (HttpConnectTimeoutException e) {
      // 握手超时是"服务连不上"（50001）。它是 HttpTimeoutException 的子类，必须排在前面，
      // 否则会被当成"等响应头超时"（50002 模型响应超时），看监控的人会以为是模型慢（ADR 0016 S2）
      log.warn("连接 AI 服务超时");
      throw new AiCallException(AiCallException.Kind.UNAVAILABLE);
    } catch (HttpTimeoutException e) {
      throw new AiCallException(AiCallException.Kind.TIMEOUT);
    } catch (IOException e) {
      log.warn("调用 AI 服务失败：{}", e.getClass().getSimpleName());
      throw new AiCallException(AiCallException.Kind.UNAVAILABLE);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new AiCallException(AiCallException.Kind.UNAVAILABLE);
    }

    String contentType = response.headers().firstValue("Content-Type").orElse("");
    if (response.statusCode() != 200
        || !contentType.toLowerCase().startsWith("text/event-stream")) {
      // 只记录状态码：响应体不转发，也不记录
      log.warn("AI 服务返回了意外的响应：status={}", response.statusCode());
      closeQuietly(response.body());
      throw new AiCallException(AiCallException.Kind.UNAVAILABLE);
    }

    Duration elapsed = Duration.ofNanos(System.nanoTime() - startedAt);
    return new AiStream(
        response.body(),
        MAX_EVENT_BYTES,
        timers,
        remaining(chat.firstTokenTimeout(), elapsed),
        remaining(chat.totalTimeout(), elapsed));
  }

  @PreDestroy
  void shutdown() {
    timers.shutdownNow();
    http.shutdownNow();
  }

  /** 还没触发也没取消的定时任务数。测试用：确认关闭之后没有给定时器留下任务。 */
  int pendingTimers() {
    return timers.getQueue().size();
  }

  /** 剩余时间；等响应头已经用掉了全部期限时也至少留 1 毫秒，让定时器照常触发。 */
  static Duration remaining(Duration limit, Duration elapsed) {
    Duration left = limit.minus(elapsed);
    return left.isNegative() || left.isZero() ? Duration.ofMillis(1) : left;
  }

  private static void closeQuietly(InputStream stream) {
    try {
      stream.close();
    } catch (IOException e) {
      // 丢弃响应，关闭失败没有可做的
    }
  }
}
