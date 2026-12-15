package com.implmind.server.security;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.web.util.matcher.RequestMatcher;
import org.springframework.test.util.ReflectionTestUtils;

/**
 * 公开路径的“不解析令牌头”必须和授权规则里的 permitAll 是同一批请求（ADR 0016 I3）：方法不同就是不同的请求， 比如 GET /api/v1/auth/login
 * 仍然需要认证，过期的头不能被悄悄忽略。
 */
class PublicPathBearerTokenResolverTest {

  private static final String EXPIRED = "expired-token";

  private static String resolve(boolean apiDocsEnabled, String method, String path) {
    RequestMatcher publicRequests =
        ReflectionTestUtils.invokeMethod(SecurityConfig.class, "publicRequests", apiDocsEnabled);
    MockHttpServletRequest request = new MockHttpServletRequest(method, path);
    request.addHeader("Authorization", "Bearer " + EXPIRED);
    return new PublicPathBearerTokenResolver(publicRequests).resolve(request);
  }

  @Test
  void loginAndRefreshIgnoreTheHeaderOnlyForPost() {
    for (String path : new String[] {"/api/v1/auth/login", "/api/v1/auth/refresh"}) {
      assertThat(resolve(true, "POST", path)).as("POST " + path).isNull();
      assertThat(resolve(true, "GET", path)).as("GET " + path).isEqualTo(EXPIRED);
      assertThat(resolve(true, "DELETE", path)).as("DELETE " + path).isEqualTo(EXPIRED);
    }
  }

  @Test
  void healthIsPublicForEveryMethod() {
    assertThat(resolve(true, "GET", "/actuator/health")).isNull();
    assertThat(resolve(true, "POST", "/actuator/health")).isNull();
  }

  @Test
  void apiDocsArePublicOnlyWhenEnabled() {
    assertThat(resolve(true, "GET", "/api/docs/openapi")).isNull();
    assertThat(resolve(false, "GET", "/api/docs/openapi")).isEqualTo(EXPIRED);
  }

  @Test
  void everyOtherPathResolvesTheHeader() {
    assertThat(resolve(true, "GET", "/api/v1/kbs")).isEqualTo(EXPIRED);
    assertThat(resolve(true, "POST", "/api/v1/chat")).isEqualTo(EXPIRED);
  }
}
