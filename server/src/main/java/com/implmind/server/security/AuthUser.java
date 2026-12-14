package com.implmind.server.security;

import java.security.Principal;

/**
 * 当前请求的登录用户，每个请求从数据库读取（ADR 0009）：角色和启用状态永远是最新的，不取自 token。
 *
 * @param role {@code ADMIN} 或 {@code MEMBER}
 */
public record AuthUser(long id, String username, String displayName, String email, String role)
    implements Principal {

  public boolean isAdmin() {
    return "ADMIN".equals(role);
  }

  @Override
  public String getName() {
    return username;
  }
}
