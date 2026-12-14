package com.implmind.server.chat;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * 问答的限流和超时（环境变量见 .env.example，约定见 docs/adr/0013-conversations-and-chat-forwarding.md）。
 *
 * @param rateLimitPerMinute 每用户任意 60 秒内最多提问次数
 * @param firstTokenTimeout 从发出请求到收到 Python 第一个事件的上限
 * @param totalTimeout 从发出请求到回答结束的上限
 */
@ConfigurationProperties(prefix = "implmind.chat")
public record ChatProperties(
    @DefaultValue("20") int rateLimitPerMinute,
    @DefaultValue("15s") Duration firstTokenTimeout,
    @DefaultValue("60s") Duration totalTimeout) {

  public static final int MAX_RATE_LIMIT = 1000;
  public static final Duration MAX_TOTAL_TIMEOUT = Duration.ofMinutes(10);

  public ChatProperties {
    if (rateLimitPerMinute < 1 || rateLimitPerMinute > MAX_RATE_LIMIT) {
      throw new IllegalArgumentException(
          "CHAT_RATE_LIMIT_PER_MINUTE 必须在 1 到 " + MAX_RATE_LIMIT + " 之间");
    }
    if (firstTokenTimeout.isZero() || firstTokenTimeout.isNegative()) {
      throw new IllegalArgumentException("CHAT_FIRST_TOKEN_TIMEOUT_SECONDS 必须大于 0");
    }
    if (totalTimeout.compareTo(firstTokenTimeout) < 0
        || totalTimeout.compareTo(MAX_TOTAL_TIMEOUT) > 0) {
      throw new IllegalArgumentException(
          "CHAT_TOTAL_TIMEOUT_SECONDS 不能小于首 token 超时，也不能超过 "
              + MAX_TOTAL_TIMEOUT.toSeconds()
              + " 秒");
    }
  }
}
