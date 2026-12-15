package com.implmind.server.security.dto;

import com.implmind.server.security.AuthUser;

/** ID 以字符串返回，避免前端精度丢失（ARCHITECTURE.md 5.1）。 */
public record MeResponse(
    String id, String username, String displayName, String email, String systemRole) {

  public static MeResponse of(AuthUser user) {
    return new MeResponse(
        Long.toString(user.id()), user.username(), user.displayName(), user.email(), user.role());
  }
}
