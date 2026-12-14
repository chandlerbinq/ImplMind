package com.implmind.server.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.implmind.server.user.entity.SysUser;
import com.implmind.server.user.mapper.SysUserMapper;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.security.authentication.AuthenticationServiceException;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.InvalidBearerTokenException;

/** JWT 到当前用户的转换：不依赖数据库，用替身映射器覆盖数据库出错这类集成测试里造不出来的情况。 */
class UserAuthenticationConverterTest {

  private final SysUserMapper users = mock(SysUserMapper.class);
  private final UserAuthenticationConverter converter = new UserAuthenticationConverter(users);

  private static Jwt jwt(String subject) {
    return Jwt.withTokenValue("t")
        .header("alg", "HS256")
        .subject(subject)
        .issuedAt(Instant.now())
        .expiresAt(Instant.now().plusSeconds(60))
        .build();
  }

  private static SysUser user(boolean enabled, String role) {
    SysUser u = new SysUser();
    u.setId(7L);
    u.setUsername("alice");
    u.setDisplayName("Alice");
    u.setEmail("a@example.com");
    u.setSystemRole(role);
    u.setEnabled(enabled);
    return u;
  }

  @Test
  void anEnabledUserBecomesAnAuthenticationWithTheCurrentRole() {
    when(users.selectById(7L)).thenReturn(user(true, "ADMIN"));

    var auth = converter.convert(jwt("7"));

    assertThat(auth.isAuthenticated()).isTrue();
    assertThat(auth.getPrincipal())
        .isEqualTo(new AuthUser(7, "alice", "Alice", "a@example.com", "ADMIN"));
    assertThat(auth.getAuthorities()).extracting("authority").containsExactly("ROLE_ADMIN");
  }

  @Test
  void aDatabaseFailureIsAnInternalErrorNotAnInvalidToken() {
    when(users.selectById(7L)).thenThrow(new DataAccessResourceFailureException("db down"));

    assertThatThrownBy(() -> converter.convert(jwt("7")))
        .isInstanceOf(AuthenticationServiceException.class)
        .isNotInstanceOf(InvalidBearerTokenException.class);
  }

  @Test
  void aMissingOrDisabledUserIsAnInvalidToken() {
    when(users.selectById(7L)).thenReturn(user(false, "MEMBER"));
    assertThatThrownBy(() -> converter.convert(jwt("7")))
        .isInstanceOf(InvalidBearerTokenException.class);

    when(users.selectById(8L)).thenReturn(null);
    assertThatThrownBy(() -> converter.convert(jwt("8")))
        .isInstanceOf(InvalidBearerTokenException.class);
  }

  @Test
  void aNullEnabledFlagCountsAsDisabled() {
    SysUser u = user(true, "MEMBER");
    u.setEnabled(null);
    when(users.selectById(7L)).thenReturn(u);
    assertThatThrownBy(() -> converter.convert(jwt("7")))
        .isInstanceOf(InvalidBearerTokenException.class);
  }

  @Test
  void aSubjectThatIsNotANumberIsAnInvalidTokenAndNeverReachesTheDatabase() {
    assertThatThrownBy(() -> converter.convert(jwt("alice")))
        .isInstanceOf(InvalidBearerTokenException.class);
    assertThatThrownBy(() -> converter.convert(jwt(null)))
        .isInstanceOf(InvalidBearerTokenException.class);
  }
}
