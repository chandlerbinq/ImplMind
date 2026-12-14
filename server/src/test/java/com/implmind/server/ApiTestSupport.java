package com.implmind.server;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.jayway.jsonpath.JsonPath;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.AbstractMockHttpServletRequestBuilder;
import tools.jackson.databind.json.JsonMapper;

/**
 * 接口集成测试的公共部分：真实的 PostgreSQL 和 Redis，走完整的过滤器链。
 *
 * <p>所有子类的注解相同，共用同一个应用上下文，不会各自再启动一套容器。每个测试开始前清空用户表和 Redis。
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
public abstract class ApiTestSupport {

  protected static final String PASSWORD = "correct-horse";

  /**
   * 充当 Python AI 服务的桩，所有测试类共用一个，随应用上下文一起复用。每个测试开始前重置。
   *
   * <p>首 token 和总超时在测试里缩短（正式默认 15 秒和 60 秒），超时测试才不用等那么久；正常的回答是毫秒级的。
   */
  protected static final StubAiServer AI = StubAiServer.start();

  @DynamicPropertySource
  static void aiProperties(DynamicPropertyRegistry registry) {
    registry.add("implmind.ai.base-url", AI::url);
    registry.add("implmind.chat.first-token-timeout", () -> "2s");
    registry.add("implmind.chat.total-timeout", () -> "4s");
  }

  @Autowired protected MockMvc mvc;
  @Autowired protected JdbcTemplate jdbc;
  @Autowired protected StringRedisTemplate redis;
  @Autowired protected PasswordEncoder encoder;
  @Autowired protected JsonMapper json;

  @BeforeEach
  void cleanState() {
    AI.reset();
    jdbc.execute("TRUNCATE sys_user CASCADE");
    redis.execute(
        (RedisCallback<Object>)
            connection -> {
              connection.serverCommands().flushAll();
              return null;
            });
  }

  protected long createUser(String username, String password, String role, boolean enabled) {
    return jdbc.queryForObject(
        "INSERT INTO sys_user (username, password_hash, display_name, system_role, enabled) "
            + "VALUES (?, ?, ?, ?, ?) RETURNING id",
        Long.class,
        username,
        encoder.encode(password),
        username.toUpperCase(),
        role,
        enabled);
  }

  protected MvcResult login(String username, String password) throws Exception {
    return mvc.perform(
            post("/api/v1/auth/login")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    json.writeValueAsString(Map.of("username", username, "password", password))))
        .andReturn();
  }

  protected String accessTokenOf(String username, String password) throws Exception {
    MvcResult result = login(username, password);
    assertThat(result.getResponse().getStatus()).as("登录 " + username).isEqualTo(200);
    return read(result, "$.data.accessToken");
  }

  protected String read(MvcResult result, String path) throws Exception {
    Object value = JsonPath.read(body(result), path);
    return String.valueOf(value);
  }

  protected String body(MvcResult result) throws Exception {
    return result.getResponse().getContentAsString(StandardCharsets.UTF_8);
  }

  protected void assertError(MvcResult result, int httpStatus, int code) throws Exception {
    assertThat(result.getResponse().getStatus())
        .as("HTTP 状态码：" + body(result))
        .isEqualTo(httpStatus);
    assertThat(read(result, "$.code")).as("错误码").isEqualTo(Integer.toString(code));
    assertThat(read(result, "$.traceId")).isNotBlank();
    assertThat(read(result, "$.traceId")).isEqualTo(result.getResponse().getHeader("X-Trace-Id"));
  }

  protected MvcResult send(
      AbstractMockHttpServletRequestBuilder<?> request, String bearer, Object body)
      throws Exception {
    if (bearer != null) {
      request.header("Authorization", "Bearer " + bearer);
    }
    if (body != null) {
      request
          .contentType(MediaType.APPLICATION_JSON)
          .content(body instanceof String s ? s : json.writeValueAsString(body));
    }
    return mvc.perform(request).andReturn();
  }

  protected MvcResult getWith(String path, String bearer) throws Exception {
    return send(get(path), bearer, null);
  }
}
