package com.implmind.server.chat.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.implmind.server.ApiTestSupport;
import com.implmind.server.TestClock;
import com.implmind.server.chat.ChatProperties;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** 滑动窗口限流（ADR 0013）：真实的 Redis，时间用可拨动的时钟。 */
class ChatRateLimiterTest extends ApiTestSupport {

  private TestClock clock;

  @BeforeEach
  void setUpClock() {
    clock = new TestClock(Instant.parse("2026-01-01T00:00:00Z"));
  }

  private ChatRateLimiter limiter(int limit) {
    return new ChatRateLimiter(
        redis, clock, new ChatProperties(limit, Duration.ofSeconds(15), Duration.ofSeconds(60)));
  }

  @Test
  void allowsTheLimitAndRefusesTheNext() {
    ChatRateLimiter limiter = limiter(3);

    assertThat(limiter.tryAcquire(1)).isTrue();
    assertThat(limiter.tryAcquire(1)).isTrue();
    assertThat(limiter.tryAcquire(1)).isTrue();
    assertThat(limiter.tryAcquire(1)).isFalse();
    assertThat(limiter.tryAcquire(1)).isFalse();
  }

  @Test
  void aLimitOfOneAllowsExactlyOne() {
    ChatRateLimiter limiter = limiter(1);

    assertThat(limiter.tryAcquire(1)).isTrue();
    assertThat(limiter.tryAcquire(1)).isFalse();
  }

  @Test
  void usersAreCountedSeparately() {
    ChatRateLimiter limiter = limiter(1);

    assertThat(limiter.tryAcquire(1)).isTrue();
    assertThat(limiter.tryAcquire(2)).isTrue();
    assertThat(limiter.tryAcquire(1)).isFalse();
    assertThat(limiter.tryAcquire(2)).isFalse();
  }

  @Test
  void theWindowSlidesRequestByRequest() {
    ChatRateLimiter limiter = limiter(3);
    assertThat(limiter.tryAcquire(1)).isTrue(); // t = 0
    clock.advance(Duration.ofSeconds(20));
    assertThat(limiter.tryAcquire(1)).isTrue(); // t = 20
    clock.advance(Duration.ofSeconds(20));
    assertThat(limiter.tryAcquire(1)).isTrue(); // t = 40

    clock.advance(Duration.ofMillis(19_999)); // t = 59.999：最早的一次还在窗口里
    assertThat(limiter.tryAcquire(1)).isFalse();

    clock.advance(Duration.ofMillis(1)); // t = 60：t = 0 的那次刚好滑出窗口
    assertThat(limiter.tryAcquire(1)).isTrue();
    assertThat(limiter.tryAcquire(1)).isFalse(); // 窗口里又是 20、40、60 三次

    clock.advance(Duration.ofSeconds(20)); // t = 80：t = 20 滑出
    assertThat(limiter.tryAcquire(1)).isTrue();
    assertThat(limiter.tryAcquire(1)).isFalse();
  }

  @Test
  void aBurstAtTheEdgeOfTwoMinutesIsNotAllowedLikeAFixedWindowWould() {
    ChatRateLimiter limiter = limiter(3);
    clock.advance(Duration.ofMillis(59_900));
    for (int i = 0; i < 3; i++) {
      assertThat(limiter.tryAcquire(1)).isTrue();
    }

    clock.advance(Duration.ofMillis(200)); // 跨过整分钟，但这三次仍在最近 60 秒内
    assertThat(limiter.tryAcquire(1)).isFalse();
  }

  @Test
  void refusedRequestsDoNotUseUpTheQuota() {
    ChatRateLimiter limiter = limiter(2);
    assertThat(limiter.tryAcquire(1)).isTrue(); // t = 0
    clock.advance(Duration.ofSeconds(1));
    assertThat(limiter.tryAcquire(1)).isTrue(); // t = 1
    for (int i = 0; i < 5; i++) {
      clock.advance(Duration.ofSeconds(1));
      assertThat(limiter.tryAcquire(1)).isFalse(); // t = 2..6：被拒绝，不记录
    }

    clock.advance(Duration.ofSeconds(54)); // t = 60：只有 t = 0 滑出，t = 1 还在
    assertThat(limiter.tryAcquire(1)).isTrue();
    assertThat(limiter.tryAcquire(1)).isFalse();
    clock.advance(Duration.ofSeconds(1)); // t = 61：t = 1 滑出；若被拒绝的也记了，这里还会是满的
    assertThat(limiter.tryAcquire(1)).isTrue();
  }

  @Test
  void theKeyIsPerUserAndExpiresWithTheWindow() {
    ChatRateLimiter limiter = limiter(3);
    limiter.tryAcquire(42);

    assertThat(redis.hasKey("chat:rate:42")).isTrue();
    assertThat(redis.hasKey("chat:rate:43")).isFalse();
    Long ttl = redis.getExpire("chat:rate:42", TimeUnit.MILLISECONDS);
    assertThat(ttl).isBetween(50_000L, 60_000L);
  }

  @Test
  void concurrentRequestsCannotExceedTheLimit() throws Exception {
    ChatRateLimiter limiter = limiter(20);
    List<Callable<Boolean>> tasks = new ArrayList<>();
    for (int i = 0; i < 100; i++) {
      tasks.add(() -> limiter.tryAcquire(7));
    }

    long allowed = 0;
    try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
      for (Future<Boolean> result : executor.invokeAll(tasks)) {
        if (result.get()) {
          allowed++;
        }
      }
    }

    assertThat(allowed).isEqualTo(20);
    assertThat(redis.opsForZSet().zCard("chat:rate:7")).isEqualTo(20);
  }

  @Test
  void requestsInTheSameMillisecondAreCountedIndividually() {
    ChatRateLimiter limiter = limiter(3);
    // 时钟不动：三次请求的时间完全相同，不能因为"分数相同"而合并成一条
    assertThat(limiter.tryAcquire(1)).isTrue();
    assertThat(limiter.tryAcquire(1)).isTrue();
    assertThat(limiter.tryAcquire(1)).isTrue();
    assertThat(limiter.tryAcquire(1)).isFalse();
    assertThat(redis.opsForZSet().zCard("chat:rate:1")).isEqualTo(3);
  }
}
