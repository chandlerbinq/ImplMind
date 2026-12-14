package com.implmind.server.kb.service;

import com.implmind.server.kb.KbRole;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

/**
 * MEMBER 的可访问知识库缓存（ARCHITECTURE.md 7.4，方案和理由见 ADR 0011）。
 *
 * <p>键带版本号：读请求写缓存时用的是它**读之前**拿到的版本；成员变更提交之后版本加一。所以一个在变更提交之前读了旧数据的请求， 写进去的是旧版本的键，之后的请求用新版本号，永远读不到它。
 *
 * <p>格式：{@code "1=MANAGER,5=VIEWER"}；空串表示"没有任何可访问的知识库"，与"没有缓存"（null）区分开。
 */
@Component
public class KbAccessCache {

  private static final Duration ENTRY_TTL = Duration.ofMinutes(10);

  /** 版本号的有效期远大于条目：条目过期之前，版本号不会先消失，旧版本的键也就不会"复活"。 */
  private static final Duration VERSION_TTL = Duration.ofDays(30);

  private final StringRedisTemplate redis;

  public KbAccessCache(StringRedisTemplate redis) {
    this.redis = redis;
  }

  public long version(long userId) {
    String value = redis.opsForValue().get(versionKey(userId));
    return value == null ? 0 : Long.parseLong(value);
  }

  public Optional<Map<Long, KbRole>> get(long userId, long version) {
    String value = redis.opsForValue().get(entryKey(userId, version));
    if (value == null) {
      return Optional.empty();
    }
    try {
      return Optional.of(parse(value));
    } catch (IllegalArgumentException e) {
      return Optional.empty(); // 内容损坏：当作没有，重新从数据库读
    }
  }

  public void put(long userId, long version, Map<Long, KbRole> roles) {
    redis.opsForValue().set(entryKey(userId, version), format(roles), ENTRY_TTL);
  }

  /** 让该用户已有的缓存全部作废。必须在数据库事务提交之后调用。 */
  public void invalidate(long userId) {
    redis.opsForValue().increment(versionKey(userId));
    redis.expire(versionKey(userId), VERSION_TTL);
  }

  static String format(Map<Long, KbRole> roles) {
    StringBuilder sb = new StringBuilder();
    roles.forEach((kbId, role) -> {
      if (!sb.isEmpty()) {
        sb.append(',');
      }
      sb.append(kbId).append('=').append(role.name());
    });
    return sb.toString();
  }

  static Map<Long, KbRole> parse(String value) {
    Map<Long, KbRole> roles = new LinkedHashMap<>();
    if (value.isEmpty()) {
      return roles;
    }
    for (String pair : value.split(",", -1)) {
      int eq = pair.indexOf('=');
      if (eq < 1) {
        throw new IllegalArgumentException("缓存内容格式错误");
      }
      roles.put(Long.parseLong(pair.substring(0, eq)), KbRole.valueOf(pair.substring(eq + 1)));
    }
    return roles;
  }

  private static String versionKey(long userId) {
    return "kbacc-ver:" + userId;
  }

  private static String entryKey(long userId, long version) {
    return "kbacc:" + userId + ":" + version;
  }
}
