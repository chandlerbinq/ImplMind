package com.implmind.server.security.service;

import com.implmind.server.security.SecurityProperties;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

/**
 * 登录锁定（ADR 0009，并发的修正见 ADR 0016 I2）：按用户名计数，不存在的用户名同样计数，所以"是否被锁"不暴露账号是否存在。
 *
 * <p>先计数、后验证：{@link #tryAttempt} 在比对口令之前原子地数一次。BCrypt 要 60 多毫秒，如果先检查锁、验证完才记失败，
 * 同一用户名的并发请求都能通过检查，一个窗口里能试的口令远多于上限。现在入口处最多放行 {@code maxFailures} 个，其余的直接拒绝并写入锁定。 验证失败后 {@link
 * #recordFailure} 在计数已经到达上限时立刻写锁，所以顺序登录时第 5 次失败之后就是锁定状态。
 *
 * <p>键里用用户名的 SHA-256：用户名是不可信的输入，不直接拼进 Redis 的键。
 */
@Component
public class LoginAttemptLimiter {

  /** 已锁定返回 0；否则计数加一（第一次设置窗口）；超过上限就写锁定键、清零计数并返回 0；否则返回 1。 */
  private static final DefaultRedisScript<Long> ENTER =
      new DefaultRedisScript<>(
          """
          if redis.call('EXISTS', KEYS[2]) == 1 then return 0 end
          local count = redis.call('INCR', KEYS[1])
          if count == 1 then redis.call('PEXPIRE', KEYS[1], ARGV[1]) end
          if count > tonumber(ARGV[2]) then
            redis.call('SET', KEYS[2], '1', 'PX', ARGV[1])
            redis.call('DEL', KEYS[1])
            return 0
          end
          return 1
          """,
          Long.class);

  /** 验证失败之后：计数已经到达上限就写锁定键并清零计数。计数不存在（已被并发请求锁定清零）则什么都不做。 */
  private static final DefaultRedisScript<Long> RECORD_FAILURE =
      new DefaultRedisScript<>(
          """
          local count = tonumber(redis.call('GET', KEYS[1]) or '0')
          if count >= tonumber(ARGV[2]) then
            redis.call('SET', KEYS[2], '1', 'PX', ARGV[1])
            redis.call('DEL', KEYS[1])
          end
          return count
          """,
          Long.class);

  private final StringRedisTemplate redis;
  private final int maxFailures;
  private final Duration lockDuration;

  public LoginAttemptLimiter(StringRedisTemplate redis, SecurityProperties props) {
    this.redis = redis;
    this.maxFailures = props.loginMaxFailures();
    this.lockDuration = Duration.ofMinutes(props.loginLockMinutes());
  }

  /** 在比对口令之前调用。返回 false 表示被锁定（包括这一次刚好超过上限），调用方不要再比对口令。 */
  public boolean tryAttempt(String username) {
    String id = digest(username);
    Long allowed =
        redis.execute(
            ENTER,
            List.of("login:fail:" + id, "login:lock:" + id),
            Long.toString(lockDuration.toMillis()),
            Integer.toString(maxFailures));
    return allowed != null && allowed == 1L;
  }

  /** 口令验证失败之后调用。 */
  public void recordFailure(String username) {
    String id = digest(username);
    redis.execute(
        RECORD_FAILURE,
        List.of("login:fail:" + id, "login:lock:" + id),
        Long.toString(lockDuration.toMillis()),
        Integer.toString(maxFailures));
  }

  public void reset(String username) {
    redis.delete("login:fail:" + digest(username));
  }

  /** 清除失败计数和锁定（管理员重置密码时，帮被锁住的用户恢复）。 */
  public void clear(String username) {
    String id = digest(username);
    redis.delete(List.of("login:fail:" + id, "login:lock:" + id));
  }

  public Duration lockDuration() {
    return lockDuration;
  }

  private static String digest(String username) {
    try {
      byte[] hash =
          MessageDigest.getInstance("SHA-256").digest(username.getBytes(StandardCharsets.UTF_8));
      return HexFormat.of().formatHex(hash);
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("JDK 必须支持 SHA-256", e);
    }
  }
}
