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
 * 登录失败锁定（ADR 0009）：按用户名计数，不存在的用户名同样计数，所以"是否被锁"不暴露账号是否存在。
 *
 * <p>键里用用户名的 SHA-256：用户名是不可信的输入，不直接拼进 Redis 的键。
 */
@Component
public class LoginAttemptLimiter {

  /** 计数加一、第一次设置窗口、达到上限就写锁定键并清零计数，三步在 Redis 里一次完成。 */
  private static final DefaultRedisScript<Long> RECORD_FAILURE =
      new DefaultRedisScript<>(
          """
          local count = redis.call('INCR', KEYS[1])
          if count == 1 then redis.call('PEXPIRE', KEYS[1], ARGV[1]) end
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

  public boolean isLocked(String username) {
    return redis.hasKey(lockKey(username));
  }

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

  private String lockKey(String username) {
    return "login:lock:" + digest(username);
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
