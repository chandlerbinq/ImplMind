package com.implmind.server.security.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.implmind.server.ApiTestSupport;
import com.implmind.server.security.SecurityProperties;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** 登录锁定：验证口令之前原子计数（ADR 0016 I2）。真实的 Redis。 */
class LoginAttemptLimiterTest extends ApiTestSupport {

  private LoginAttemptLimiter limiter;

  @BeforeEach
  void setUp() {
    limiter = limiter(5, 15);
  }

  private LoginAttemptLimiter limiter(int maxFailures, int lockMinutes) {
    return new LoginAttemptLimiter(
        redis,
        new SecurityProperties(
            "test-only-jwt-secret-0123456789abcdef-test-only",
            30,
            7,
            "admin",
            "",
            maxFailures,
            lockMinutes));
  }

  private String onlyKey(String pattern) {
    return redis.keys(pattern).iterator().next();
  }

  @Test
  void theFirstFiveAttemptsPassAndTheSixthIsRefusedAndLocks() {
    for (int i = 1; i <= 5; i++) {
      assertThat(limiter.tryAttempt("alice")).as("第 %d 次", i).isTrue();
    }

    assertThat(limiter.tryAttempt("alice")).isFalse();

    assertThat(redis.keys("login:lock:*")).hasSize(1);
    assertThat(redis.keys("login:fail:*")).as("锁定时计数清零").isEmpty();
  }

  @Test
  void whileLockedNothingIsCountedAnyMore() {
    for (int i = 0; i < 6; i++) {
      limiter.tryAttempt("alice");
    }

    for (int i = 0; i < 10; i++) {
      assertThat(limiter.tryAttempt("alice")).isFalse();
    }

    assertThat(redis.keys("login:fail:*")).isEmpty();
  }

  @Test
  void aFailureThatBringsTheCountToTheLimitLocksRightAway() {
    for (int i = 1; i <= 5; i++) {
      assertThat(limiter.tryAttempt("alice")).isTrue();
      limiter.recordFailure("alice");
    }

    // 不用等第 6 次尝试：第 5 次失败之后就已经是锁定状态
    assertThat(redis.keys("login:lock:*")).hasSize(1);
    assertThat(redis.keys("login:fail:*")).isEmpty();
    assertThat(limiter.tryAttempt("alice")).isFalse();
  }

  @Test
  void aFailureBelowTheLimitDoesNotLock() {
    for (int i = 1; i <= 4; i++) {
      limiter.tryAttempt("alice");
      limiter.recordFailure("alice");
    }

    assertThat(redis.keys("login:lock:*")).isEmpty();
    assertThat(redis.opsForValue().get(onlyKey("login:fail:*"))).isEqualTo("4");
  }

  @Test
  void recordingAFailureWithoutACounterDoesNothing() {
    // 并发的请求已经把它锁定并清零：迟到的失败记录不能再造出一个计数
    limiter.recordFailure("alice");

    assertThat(redis.keys("login:*")).isEmpty();
  }

  @Test
  void aSuccessfulLoginClearsTheCounterButNotAnExistingLock() {
    limiter.tryAttempt("alice");
    limiter.tryAttempt("alice");
    limiter.reset("alice");
    assertThat(redis.keys("login:fail:*")).isEmpty();

    for (int i = 0; i < 6; i++) {
      limiter.tryAttempt("alice");
    }
    limiter.reset("alice");
    assertThat(redis.keys("login:lock:*")).hasSize(1);
  }

  @Test
  void clearRemovesBothTheCounterAndTheLock() {
    for (int i = 0; i < 6; i++) {
      limiter.tryAttempt("alice");
    }
    limiter.tryAttempt("bob");

    limiter.clear("alice");

    assertThat(limiter.tryAttempt("alice")).isTrue();
    assertThat(redis.keys("login:lock:*")).isEmpty();
  }

  @Test
  void usersAreCountedSeparatelyAndTheKeysDoNotContainTheUsername() {
    for (int i = 0; i < 6; i++) {
      limiter.tryAttempt("alice");
    }

    assertThat(limiter.tryAttempt("bob")).isTrue();
    assertThat(redis.keys("login:*"))
        .noneMatch(key -> key.contains("alice") || key.contains("bob"));
  }

  @Test
  void theLimitAndTheLockDurationComeFromTheConfiguration() {
    LoginAttemptLimiter strict = limiter(3, 2);

    assertThat(strict.tryAttempt("alice")).isTrue();
    assertThat(strict.tryAttempt("alice")).isTrue();
    assertThat(strict.tryAttempt("alice")).isTrue();
    assertThat(strict.tryAttempt("alice")).isFalse();

    Long ttl = redis.getExpire(onlyKey("login:lock:*"), TimeUnit.SECONDS);
    assertThat(ttl).isBetween(100L, 120L);
    assertThat(strict.lockDuration().toMinutes()).isEqualTo(2);
  }

  @Test
  void theCounterWindowStartsAtTheFirstAttemptAndIsNotExtendedByTheNext() {
    limiter.tryAttempt("alice");
    String key = onlyKey("login:fail:*");
    Long first = redis.getExpire(key, TimeUnit.SECONDS);
    assertThat(first).isBetween(14L * 60, 15L * 60);

    redis.expire(key, java.time.Duration.ofSeconds(100));
    limiter.tryAttempt("alice");

    assertThat(redis.getExpire(key, TimeUnit.SECONDS)).isLessThanOrEqualTo(100L);
  }

  @Test
  void aHundredConcurrentAttemptsLetExactlyFivePass() throws Exception {
    List<Callable<Boolean>> tasks = new ArrayList<>();
    for (int i = 0; i < 100; i++) {
      tasks.add(() -> limiter.tryAttempt("alice"));
    }

    long passed = 0;
    try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
      for (Future<Boolean> result : executor.invokeAll(tasks)) {
        if (result.get()) {
          passed++;
        }
      }
    }

    assertThat(passed).isEqualTo(5);
    assertThat(redis.keys("login:lock:*")).hasSize(1);
  }
}
