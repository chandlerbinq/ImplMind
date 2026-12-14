package com.implmind.server.user.dto;

import com.implmind.server.user.entity.SysUser;
import java.time.OffsetDateTime;

/** 用户的对外视图。没有密码哈希；ID 以字符串返回（ARCHITECTURE.md 5.1）。 */
public record UserView(
    String id,
    String username,
    String displayName,
    String email,
    String systemRole,
    boolean enabled,
    OffsetDateTime lastLoginAt,
    OffsetDateTime createdAt) {

  public static UserView of(SysUser user) {
    return new UserView(
        Long.toString(user.getId()),
        user.getUsername(),
        user.getDisplayName(),
        user.getEmail(),
        user.getSystemRole(),
        Boolean.TRUE.equals(user.getEnabled()),
        user.getLastLoginAt(),
        user.getCreatedAt());
  }
}
