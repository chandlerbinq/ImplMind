package com.implmind.server.security;

import com.implmind.server.user.entity.SysUser;
import com.implmind.server.user.mapper.SysUserMapper;
import java.util.List;
import org.springframework.dao.DataAccessException;
import org.springframework.security.authentication.AuthenticationServiceException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.InvalidBearerTokenException;
import org.springframework.stereotype.Component;

/**
 * 把验证通过的 JWT 变成当前用户：按 sub 查一次 sys_user，用数据库里的启用状态和角色（ADR 0009）。
 *
 * <p>用户不存在或已禁用，按未登录处理（40101）。数据库出错抛 {@link AuthenticationServiceException}，由入口点 返回 500，而不是误报"未登录"。
 */
@Component
public class UserAuthenticationConverter {

  private final SysUserMapper users;

  public UserAuthenticationConverter(SysUserMapper users) {
    this.users = users;
  }

  public UsernamePasswordAuthenticationToken convert(Jwt jwt) {
    long userId;
    try {
      userId = Long.parseLong(jwt.getSubject());
    } catch (NumberFormatException e) {
      throw new InvalidBearerTokenException("token 的 sub 不是用户 id");
    }
    SysUser user;
    try {
      user = users.selectById(userId);
    } catch (DataAccessException e) {
      throw new AuthenticationServiceException("读取用户失败", e);
    }
    if (user == null || !Boolean.TRUE.equals(user.getEnabled())) {
      throw new InvalidBearerTokenException("用户不存在或已禁用");
    }
    AuthUser principal =
        new AuthUser(
            user.getId(),
            user.getUsername(),
            user.getDisplayName(),
            user.getEmail(),
            user.getSystemRole());
    return UsernamePasswordAuthenticationToken.authenticated(
        principal, jwt, List.of(new SimpleGrantedAuthority("ROLE_" + user.getSystemRole())));
  }
}
