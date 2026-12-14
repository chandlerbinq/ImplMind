package com.implmind.server.chat.service;

import com.implmind.server.chat.ChatProperties;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

/**
 * 问答限流：每个用户任意 60 秒内最多 {@code CHAT_RATE_LIMIT_PER_MINUTE} 次（滑动窗口，ADR 0013）。
 *
 * <p>每个用户一个 Redis 有序集合，成员是每次请求，分数是请求时间（毫秒）。"清理窗口外的、数一数、没超就加一条"在一个 Lua
 * 脚本里完成，并发请求不会同时越过上限。被拒绝的请求不占名额。
 */
@Component
public class ChatRateLimiter {

  static final Duration WINDOW = Duration.ofSeconds(60);

  private static final DefaultRedisScript<Long> TRY_ACQUIRE =
      new DefaultRedisScript<>(
          """
          local now = tonumber(ARGV[1])
          local window = tonumber(ARGV[2])
          redis.call('ZREMRANGEBYSCORE', KEYS[1], '-inf', now - window)
          if redis.call('ZCARD', KEYS[1]) >= tonumber(ARGV[3]) then
            return 0
          end
          redis.call('ZADD', KEYS[1], now, ARGV[4])
          redis.call('PEXPIRE', KEYS[1], window)
          return 1
          """,
          Long.class);

  private final StringRedisTemplate redis;
  private final Clock clock;
  private final int limit;

  public ChatRateLimiter(StringRedisTemplate redis, Clock clock, ChatProperties props) {
    this.redis = redis;
    this.clock = clock;
    this.limit = props.rateLimitPerMinute();
  }

  /** 记一次请求。窗口内已满则返回 false，且不记录。 */
  public boolean tryAcquire(long userId) {
    Long result =
        redis.execute(
            TRY_ACQUIRE,
            List.of("chat:rate:" + userId),
            Long.toString(clock.millis()),
            Long.toString(WINDOW.toMillis()),
            Integer.toString(limit),
            UUID.randomUUID().toString());
    return result != null && result == 1L;
  }
}
