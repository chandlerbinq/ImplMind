package com.implmind.server.security;

import static org.assertj.core.api.Assertions.assertThat;

import com.jayway.jsonpath.JsonPath;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.AuthenticationServiceException;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.jwt.JwtValidationException;
import org.springframework.security.oauth2.server.resource.InvalidBearerTokenException;
import tools.jackson.databind.json.JsonMapper;

/** 过滤器链里的 401、403、500 的响应格式。 */
class JsonAuthHandlersTest {

  private final JsonAuthHandlers handlers = new JsonAuthHandlers(JsonMapper.builder().build());
  private final MockHttpServletRequest request = new MockHttpServletRequest();
  private final MockHttpServletResponse response = new MockHttpServletResponse();

  private String body() throws Exception {
    return response.getContentAsString(StandardCharsets.UTF_8);
  }

  private static InvalidBearerTokenException invalidToken(String description) {
    return new InvalidBearerTokenException(
        "decode failed",
        new JwtValidationException(
            "invalid", List.of(new OAuth2Error("invalid_token", description, null))));
  }

  @Test
  void anInvalidTokenIs401With40101AndABearerChallenge() throws Exception {
    handlers.commence(request, response, invalidToken("Signature verification failed"));

    assertThat(response.getStatus()).isEqualTo(401);
    assertThat(JsonPath.<Integer>read(body(), "$.code")).isEqualTo(40101);
    assertThat(response.getHeader("WWW-Authenticate")).isEqualTo("Bearer");
    assertThat(response.getContentType()).startsWith("application/json");
    assertThat(response.getCharacterEncoding()).isEqualToIgnoringCase("UTF-8");
  }

  @Test
  void anExpiredTokenIs40102() throws Exception {
    handlers.commence(request, response, invalidToken("Jwt expired at 2026-01-01T00:00:00Z"));

    assertThat(response.getStatus()).isEqualTo(401);
    assertThat(JsonPath.<Integer>read(body(), "$.code")).isEqualTo(40102);
    assertThat(JsonPath.<String>read(body(), "$.message")).isEqualTo("登录已过期");
  }

  @Test
  void anyOtherAuthenticationFailureIs40101() throws Exception {
    handlers.commence(request, response, new BadCredentialsException("nope"));
    assertThat(JsonPath.<Integer>read(body(), "$.code")).isEqualTo(40101);
  }

  @Test
  void aValidationErrorWithoutADescriptionIsNotTreatedAsExpired() throws Exception {
    handlers.commence(request, response, invalidToken(null));
    assertThat(JsonPath.<Integer>read(body(), "$.code")).isEqualTo(40101);
  }

  @Test
  void aDatabaseFailureWhileReadingTheUserIs500NotAFalse401() throws Exception {
    // 返回 401 会让前端把用户踢回登录页，而问题出在服务端
    handlers.commence(
        request,
        response,
        new AuthenticationServiceException("读取用户失败：password authentication failed for x"));

    assertThat(response.getStatus()).isEqualTo(500);
    assertThat(JsonPath.<Integer>read(body(), "$.code")).isEqualTo(50000);
    assertThat(body()).doesNotContain("password authentication failed");
    assertThat(response.getHeader("WWW-Authenticate")).isNull();
  }

  @Test
  void aDeniedRequestIs403With40300() throws Exception {
    handlers.handle(request, response, new AccessDeniedException("denied"));

    assertThat(response.getStatus()).isEqualTo(403);
    assertThat(JsonPath.<Integer>read(body(), "$.code")).isEqualTo(40300);
    assertThat(JsonPath.<String>read(body(), "$.message")).isEqualTo("无权限");
    assertThat(body()).doesNotContain("denied");
  }

  @Test
  void theExpiredCheckLooksThroughWrappedCauses() {
    assertThat(JsonAuthHandlers.isExpired(invalidToken("Jwt expired at x"))).isTrue();
    assertThat(JsonAuthHandlers.isExpired(invalidToken("Jwt expired"))).isTrue();
    assertThat(JsonAuthHandlers.isExpired(invalidToken("Jwt not yet valid"))).isFalse();
    assertThat(JsonAuthHandlers.isExpired(new RuntimeException("Jwt expired at x"))).isFalse();
  }
}
