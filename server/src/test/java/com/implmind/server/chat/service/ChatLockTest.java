package com.implmind.server.chat.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

import com.implmind.server.ApiTestSupport;
import com.implmind.server.chat.ChatProperties;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisSystemException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

/** 会话并发锁（ADR 0013）：真实的 Redis。 */
class ChatLockTest extends ApiTestSupport {

  private ChatLock lock() {
    return new ChatLock(redis, Duration.ofSeconds(90));
  }

  @Test
  void onlyOneHolderPerConversation() {
    ChatLock lock = lock();

    Optional<ChatLock.Lease> first = lock.tryAcquire(1);
    assertThat(first).isPresent();
    assertThat(lock.tryAcquire(1)).isEmpty();
    // 别的会话互不影响
    Optional<ChatLock.Lease> other = lock.tryAcquire(2);
    assertThat(other).isPresent();
  }

  @Test
  void closingReleasesTheLock() {
    ChatLock lock = lock();
    ChatLock.Lease lease = lock.tryAcquire(1).orElseThrow();

    lease.close();

    assertThat(redis.hasKey("chat:lock:1")).isFalse();
    assertThat(lock.tryAcquire(1)).isPresent();
  }

  @Test
  void worksWithTryWithResources() {
    ChatLock lock = lock();
    try (ChatLock.Lease ignored = lock.tryAcquire(1).orElseThrow()) {
      assertThat(lock.tryAcquire(1)).isEmpty();
    }
    assertThat(lock.tryAcquire(1)).isPresent();
  }

  @Test
  void closingTwiceDoesNotReleaseSomeoneElsesLock() {
    ChatLock lock = lock();
    ChatLock.Lease first = lock.tryAcquire(1).orElseThrow();
    first.close();
    ChatLock.Lease second = lock.tryAcquire(1).orElseThrow();

    first.close(); // 重复关闭：什么也不做

    assertThat(redis.hasKey("chat:lock:1")).isTrue();
    assertThat(lock.tryAcquire(1)).isEmpty();
    second.close();
  }

  @Test
  void aLateReleaseAfterExpiryDoesNotDeleteTheNewHoldersLock() throws Exception {
    ChatLock lock = new ChatLock(redis, Duration.ofMillis(150));
    ChatLock.Lease slow = lock.tryAcquire(1).orElseThrow();
    Thread.sleep(300); // 锁已过期
    ChatLock.Lease newHolder = lock.tryAcquire(1).orElseThrow();

    slow.close(); // 迟到的释放：值对不上，不能删

    assertThat(redis.hasKey("chat:lock:1")).isTrue();
    assertThat(lock.tryAcquire(1)).isEmpty();
    newHolder.close();
    assertThat(redis.hasKey("chat:lock:1")).isFalse();
  }

  @Test
  void theLockExpiresOnItsOwnWhenNobodyReleasesIt() throws Exception {
    ChatLock lock = new ChatLock(redis, Duration.ofMillis(150));
    lock.tryAcquire(1).orElseThrow();
    assertThat(lock.tryAcquire(1)).isEmpty();

    Thread.sleep(300);

    assertThat(lock.tryAcquire(1)).isPresent();
  }

  @Test
  void theTtlIsTheTotalTimeoutPlus30Seconds() {
    ChatProperties props = new ChatProperties(20, Duration.ofSeconds(15), Duration.ofSeconds(60));
    ChatLock lock = new ChatLock(redis, props);

    lock.tryAcquire(1).orElseThrow();

    Long ttl = redis.getExpire("chat:lock:1", TimeUnit.MILLISECONDS);
    assertThat(ttl).isBetween(80_000L, 90_000L);
  }

  @Test
  void aFailureWhileReleasingIsSwallowedAndTheLockExpiresLater() {
    StringRedisTemplate broken =
        new StringRedisTemplate(redis.getConnectionFactory()) {
          @Override
          public <T> T execute(RedisScript<T> script, List<String> keys, Object... args) {
            throw new RedisSystemException("模拟释放失败", new IllegalStateException());
          }
        };
    broken.afterPropertiesSet();
    ChatLock.Lease lease = new ChatLock(broken, Duration.ofSeconds(90)).tryAcquire(1).orElseThrow();

    assertThatCode(lease::close).doesNotThrowAnyException();

    // 没有释放成功，锁还在，靠 TTL 过期
    assertThat(redis.hasKey("chat:lock:1")).isTrue();
  }

  @Test
  void onlyOneOfManyConcurrentCallersGetsTheLock() throws Exception {
    ChatLock lock = lock();
    List<Callable<Boolean>> tasks = new ArrayList<>();
    for (int i = 0; i < 50; i++) {
      tasks.add(() -> lock.tryAcquire(9).isPresent());
    }

    long winners = 0;
    try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
      for (Future<Boolean> result : executor.invokeAll(tasks)) {
        if (result.get()) {
          winners++;
        }
      }
    }

    assertThat(winners).isEqualTo(1);
  }
}
