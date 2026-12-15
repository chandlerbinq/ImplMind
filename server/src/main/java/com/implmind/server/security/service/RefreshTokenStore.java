package com.implmind.server.security.service;

import com.implmind.server.security.SecurityProperties;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Optional;
import java.util.Set;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

/**
 * refresh token：不透明的随机串（ADR 0009）。Redis 只存它的 SHA-256 摘要，所以 Redis 的内容泄露也拿不到可用的 token。
 *
 * <p>键：{@code refresh:{摘要}} → 用户 id；{@code user-refresh:{用户 id}} → 该用户全部摘要的集合，供一次作废。
 */
@Component
public class RefreshTokenStore {

  private static final SecureRandom RANDOM = new SecureRandom();

  private final StringRedisTemplate redis;
  private final Duration ttl;

  public RefreshTokenStore(StringRedisTemplate redis, SecurityProperties props) {
    this.redis = redis;
    this.ttl = Duration.ofDays(props.refreshTtlDays());
  }

  /** 为用户签发一个新的 refresh token。 */
  public String issue(long userId) {
    byte[] bytes = new byte[32];
    RANDOM.nextBytes(bytes);
    String token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    String digest = digest(token);
    redis.opsForValue().set(tokenKey(digest), Long.toString(userId), ttl);
    redis.opsForSet().add(userKey(userId), digest);
    redis.expire(userKey(userId), ttl);
    return token;
  }

  /** 使用并作废：返回它属于哪个用户。{@code GETDEL} 是原子的，同一个 token 并发使用两次，只有一次成功。 token 不存在、已用过、已过期、已被作废都返回空。 */
  public Optional<Long> consume(String token) {
    String digest = digest(token);
    String value = redis.opsForValue().getAndDelete(tokenKey(digest));
    if (value == null) {
      return Optional.empty();
    }
    long userId = Long.parseLong(value);
    redis.opsForSet().remove(userKey(userId), digest);
    return Optional.of(userId);
  }

  /** 登出：只作废属于该用户的 token。别人的 token 即使被知道也不受影响。 */
  public void revoke(String token, long userId) {
    String digest = digest(token);
    String value = redis.opsForValue().get(tokenKey(digest));
    if (value != null && value.equals(Long.toString(userId))) {
      redis.delete(tokenKey(digest));
      redis.opsForSet().remove(userKey(userId), digest);
    }
  }

  /** 禁用账号、重置密码时：作废该用户的全部 refresh token。 */
  public void revokeAll(long userId) {
    Set<String> digests = redis.opsForSet().members(userKey(userId));
    if (digests != null) {
      digests.forEach(d -> redis.delete(tokenKey(d)));
    }
    redis.delete(userKey(userId));
  }

  private static String tokenKey(String digest) {
    return "refresh:" + digest;
  }

  private static String userKey(long userId) {
    return "user-refresh:" + userId;
  }

  static String digest(String token) {
    try {
      byte[] hash =
          MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.UTF_8));
      return HexFormat.of().formatHex(hash);
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("JDK 必须支持 SHA-256", e);
    }
  }
}
