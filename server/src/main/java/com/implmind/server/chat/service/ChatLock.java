package com.implmind.server.chat.service;

import com.implmind.server.chat.ChatProperties;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

/**
 * 同一个会话同一时刻只处理一个提问（ADR 0013）。
 *
 * <p>{@code SET NX PX} 抢锁，值是随机串；释放时比较值再删除，所以锁过期后被别人拿走，原持有者迟到的释放不会误删别人的锁。TTL 比一次回答的总超时长，进程崩溃时锁会自己失效。
 */
@Component
public class ChatLock {

  private static final Logger log = LoggerFactory.getLogger(ChatLock.class);

  /** 比总超时多出来的时间：留给保存消息等收尾工作。 */
  static final Duration MARGIN = Duration.ofSeconds(30);

  private static final DefaultRedisScript<Long> RELEASE =
      new DefaultRedisScript<>(
          """
          if redis.call('GET', KEYS[1]) == ARGV[1] then
            return redis.call('DEL', KEYS[1])
          end
          return 0
          """,
          Long.class);

  private final StringRedisTemplate redis;
  private final Duration ttl;

  @Autowired
  public ChatLock(StringRedisTemplate redis, ChatProperties props) {
    this(redis, props.totalTimeout().plus(MARGIN));
  }

  ChatLock(StringRedisTemplate redis, Duration ttl) {
    this.redis = redis;
    this.ttl = ttl;
  }

  /** 抢锁。已被占用返回空。 */
  public Optional<Lease> tryAcquire(long conversationId) {
    String key = "chat:lock:" + conversationId;
    String token = UUID.randomUUID().toString();
    Boolean acquired = redis.opsForValue().setIfAbsent(key, token, ttl);
    return Boolean.TRUE.equals(acquired) ? Optional.of(new Lease(key, token)) : Optional.empty();
  }

  /** 持有的锁。关闭即释放，重复关闭无害。 */
  public final class Lease implements AutoCloseable {

    private final String key;
    private final String token;
    private final AtomicBoolean released = new AtomicBoolean();

    private Lease(String key, String token) {
      this.key = key;
      this.token = token;
    }

    @Override
    public void close() {
      if (!released.compareAndSet(false, true)) {
        return;
      }
      try {
        redis.execute(RELEASE, List.of(key), token);
      } catch (RuntimeException e) {
        // 释放失败不能掩盖回答本身的结果；锁会在 TTL 之后自己失效
        log.warn("释放会话锁失败，等待它过期：{}", e.getClass().getSimpleName());
      }
    }
  }
}
