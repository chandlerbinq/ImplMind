package com.implmind.server.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.implmind.server.TestcontainersConfiguration;
import com.implmind.server.security.service.JwtService;
import com.jayway.jsonpath.JsonPath;
import com.nimbusds.jose.jwk.source.ImmutableSecret;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

/** 认证与权限（ADR 0009）：真实的 PostgreSQL 和 Redis，走完整的过滤器链。 */
@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class AuthIntegrationTest {

  @Autowired MockMvc mvc;
  @Autowired JdbcTemplate jdbc;
  @Autowired StringRedisTemplate redis;
  @Autowired PasswordEncoder encoder;
  @Autowired SecurityProperties props;
  @Autowired JwtService jwt;

  @BeforeEach
  void cleanState() {
    jdbc.execute("TRUNCATE sys_user CASCADE");
    redis.execute(
        (RedisCallback<Object>)
            connection -> {
              connection.serverCommands().flushAll();
              return null;
            });
  }

  // ------------------------------------------------------------------ 辅助

  private long createUser(String username, String password, String role, boolean enabled) {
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

  private MvcResult login(String username, String password) throws Exception {
    return mvc.perform(
            post("/api/v1/auth/login")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"username\":\"" + username + "\",\"password\":\"" + password + "\"}"))
        .andReturn();
  }

  private String read(MvcResult result, String path) throws Exception {
    return JsonPath.read(result.getResponse().getContentAsString(StandardCharsets.UTF_8), path)
        .toString();
  }

  private String accessTokenOf(String username, String password) throws Exception {
    MvcResult result = login(username, password);
    assertThat(result.getResponse().getStatus()).isEqualTo(200);
    return read(result, "$.data.accessToken");
  }

  private MvcResult refresh(String token) throws Exception {
    return mvc.perform(
            post("/api/v1/auth/refresh")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"refreshToken\":\"" + token + "\"}"))
        .andReturn();
  }

  private MvcResult me(String bearer) throws Exception {
    var request = get("/api/v1/auth/me");
    if (bearer != null) {
      request.header("Authorization", "Bearer " + bearer);
    }
    return mvc.perform(request).andReturn();
  }

  private void assertError(MvcResult result, int httpStatus, int code) throws Exception {
    assertThat(result.getResponse().getStatus()).as("HTTP 状态码").isEqualTo(httpStatus);
    assertThat(read(result, "$.code")).as("错误码").isEqualTo(Integer.toString(code));
    // 过滤器链里写出的错误响应也带 traceId，且与响应头一致
    assertThat(read(result, "$.traceId")).isNotBlank();
    assertThat(read(result, "$.traceId")).isEqualTo(result.getResponse().getHeader("X-Trace-Id"));
  }

  // ------------------------------------------------------------------ 登录

  @Test
  void loginReturnsTokensAndTheConfiguredLifetime() throws Exception {
    long id = createUser("alice", "correct-horse", "MEMBER", true);

    MvcResult result = login("alice", "correct-horse");

    assertThat(result.getResponse().getStatus()).isEqualTo(200);
    assertThat(read(result, "$.code")).isEqualTo("0");
    assertThat(read(result, "$.data.accessToken")).isNotBlank();
    assertThat(read(result, "$.data.refreshToken")).isNotBlank();
    assertThat(read(result, "$.data.expiresIn")).isEqualTo("1800");
    assertThat(
            jdbc.queryForObject(
                "SELECT last_login_at IS NOT NULL FROM sys_user WHERE id = ?", Boolean.class, id))
        .isTrue();
  }

  @Test
  void wrongPasswordUnknownUserAndDisabledUserGetTheSameError() throws Exception {
    createUser("alice", "correct-horse", "MEMBER", true);
    createUser("bob", "correct-horse", "MEMBER", false);

    MvcResult wrongPassword = login("alice", "wrong-password");
    MvcResult unknownUser = login("ghost", "correct-horse");
    MvcResult disabled = login("bob", "correct-horse"); // 密码正确，但账号被禁用

    for (MvcResult r : List.of(wrongPassword, unknownUser, disabled)) {
      assertError(r, 401, 40103);
    }
    assertThat(read(unknownUser, "$.message")).isEqualTo(read(wrongPassword, "$.message"));
    assertThat(read(disabled, "$.message")).isEqualTo(read(wrongPassword, "$.message"));
  }

  @Test
  void fiveFailuresLockTheAccountEvenForTheRightPassword() throws Exception {
    createUser("alice", "correct-horse", "MEMBER", true);

    for (int i = 1; i <= 5; i++) {
      assertError(login("alice", "wrong-" + i), 401, 40103);
    }
    // 第 6 次密码正确，也被拒绝：锁定期间不检查密码
    MvcResult locked = login("alice", "correct-horse");

    assertError(locked, 429, 42900);
    assertThat(read(locked, "$.message")).contains("15 分钟");
    Set<String> lockKeys = redis.keys("login:lock:*");
    assertThat(lockKeys).hasSize(1);
    assertThat(redis.getExpire(lockKeys.iterator().next(), TimeUnit.SECONDS))
        .isBetween(14L * 60, 15L * 60);
  }

  @Test
  void concurrentWrongPasswordsCannotTryMoreThanFiveGuesses() throws Exception {
    createUser("alice", "correct-horse", "MEMBER", true);
    List<Callable<Integer>> attempts = new ArrayList<>();
    for (int i = 0; i < 40; i++) {
      int n = i;
      attempts.add(() -> login("alice", "wrong-" + n).getResponse().getStatus());
    }

    int wrong = 0;
    int refused = 0;
    try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
      for (Future<Integer> status : executor.invokeAll(attempts)) {
        switch (status.get()) {
          case 401 -> wrong++;
          case 429 -> refused++;
          default -> throw new AssertionError("意外的状态码 " + status.get());
        }
      }
    }

    // 先检查锁、验证完才计数的写法，40 个请求会都通过检查：这里只有 5 个真正比对了口令
    assertThat(wrong).as("真正比对了口令的请求数").isEqualTo(5);
    assertThat(refused).isEqualTo(35);
    assertError(login("alice", "correct-horse"), 429, 42900);
  }

  @Test
  void aUsernameWithNulIsAnOrdinaryFailedLoginNotAServerError() throws Exception {
    createUser("alice", "correct-horse", "MEMBER", true);

    // PostgreSQL 的文本里不能有 NUL，直接拿去查会得到 22021 然后 500（ADR 0016 S3）。
    // login() 用字符串拼 JSON，这里要写成 JSON 的转义 \\u0000，而不是一个真正的 NUL 字符
    String usernameWithNul = "ali\\u0000ce";
    for (int i = 0; i < 5; i++) {
      assertError(login(usernameWithNul, "whatever-" + i), 401, 40103);
    }

    // 和不存在的用户名一样计数：第 6 次被锁定
    assertError(login(usernameWithNul, "whatever"), 429, 42900);
    // 别的用户不受影响
    assertThat(login("alice", "correct-horse").getResponse().getStatus()).isEqualTo(200);
  }

  @Test
  void aNonexistentUsernameIsLockedTooSoLockingDoesNotRevealWhichAccountsExist() throws Exception {
    for (int i = 0; i < 5; i++) {
      assertError(login("ghost", "whatever-" + i), 401, 40103);
    }
    assertError(login("ghost", "whatever"), 429, 42900);
  }

  @Test
  void lockingOneUserDoesNotLockAnother() throws Exception {
    createUser("alice", "correct-horse", "MEMBER", true);
    createUser("bob", "correct-horse", "MEMBER", true);
    for (int i = 0; i < 5; i++) {
      login("alice", "wrong-" + i);
    }
    assertThat(login("bob", "correct-horse").getResponse().getStatus()).isEqualTo(200);
  }

  @Test
  void aSuccessfulLoginResetsTheFailureCounter() throws Exception {
    createUser("alice", "correct-horse", "MEMBER", true);
    for (int i = 0; i < 4; i++) {
      login("alice", "wrong-" + i);
    }
    assertThat(login("alice", "correct-horse").getResponse().getStatus()).isEqualTo(200);
    for (int i = 0; i < 4; i++) {
      assertError(login("alice", "wrong-again-" + i), 401, 40103); // 重新数，还没到 5 次
    }
    assertThat(login("alice", "correct-horse").getResponse().getStatus()).isEqualTo(200);
  }

  @Test
  void theLockEndsWhenItsRedisKeyExpires() throws Exception {
    createUser("alice", "correct-horse", "MEMBER", true);
    for (int i = 0; i < 5; i++) {
      login("alice", "wrong-" + i);
    }
    assertError(login("alice", "correct-horse"), 429, 42900);

    redis.delete(redis.keys("login:lock:*")); // 等价于 15 分钟后键过期

    assertThat(login("alice", "correct-horse").getResponse().getStatus()).isEqualTo(200);
  }

  @Test
  void aPasswordLongerThan72BytesIsNotComparedOnItsFirst72Bytes() throws Exception {
    // BCrypt 只取前 72 字节：不拦的话，"A"×72 加任何后缀都能登录
    String seventyTwo = "A".repeat(72);
    createUser("alice", seventyTwo, "MEMBER", true);

    assertThat(login("alice", seventyTwo).getResponse().getStatus()).isEqualTo(200);
    assertError(login("alice", seventyTwo + "X"), 401, 40103);
  }

  @Test
  void aMultiByteLongPasswordIsMeasuredInBytesNotCharacters() throws Exception {
    String forty = "密".repeat(40); // 40 个字符，120 字节
    createUser("alice", "correct-horse", "MEMBER", true);
    assertError(login("alice", forty), 401, 40103);
  }

  @Test
  void passwordsAreStoredAsBCryptHashes() {
    long id = createUser("alice", "correct-horse", "MEMBER", true);
    String hash =
        jdbc.queryForObject("SELECT password_hash FROM sys_user WHERE id = ?", String.class, id);
    assertThat(hash).startsWith("$2").doesNotContain("correct-horse");
  }

  @Test
  void loginRequiresBothFieldsAndLimitsTheirSize() throws Exception {
    MvcResult noPassword =
        mvc.perform(
                post("/api/v1/auth/login")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("{\"username\":\"alice\"}"))
            .andReturn();
    assertThat(noPassword.getResponse().getStatus()).isEqualTo(400);
    assertThat(read(noPassword, "$.code")).isEqualTo("40001");

    MvcResult huge = login("alice", "x".repeat(10_000));
    assertThat(huge.getResponse().getStatus()).isEqualTo(400);

    MvcResult longName = login("n".repeat(65), "correct-horse");
    assertThat(longName.getResponse().getStatus()).isEqualTo(400);
  }

  // ------------------------------------------------------------------ access token

  @Test
  void meReturnsTheCurrentUserWithIdsAsStrings() throws Exception {
    long id = createUser("alice", "correct-horse", "MEMBER", true);
    String token = accessTokenOf("alice", "correct-horse");

    MvcResult result = me(token);

    assertThat(result.getResponse().getStatus()).isEqualTo(200);
    assertThat(read(result, "$.data.id")).isEqualTo(Long.toString(id));
    assertThat(
            JsonPath.<Object>read(
                    result.getResponse().getContentAsString(StandardCharsets.UTF_8), "$.data.id")
                .getClass())
        .isEqualTo(String.class);
    assertThat(read(result, "$.data.username")).isEqualTo("alice");
    assertThat(read(result, "$.data.displayName")).isEqualTo("ALICE");
    assertThat(read(result, "$.data.systemRole")).isEqualTo("MEMBER");
  }

  @Test
  void theTokenCarriesNoRoleAndExpiresAfterTheConfiguredTime() throws Exception {
    createUser("alice", "correct-horse", "ADMIN", true);
    String token = accessTokenOf("alice", "correct-horse");

    String payload = new String(Base64.getUrlDecoder().decode(token.split("\\.")[1]));
    Set<String> claims = JsonPath.<java.util.Map<String, Object>>read(payload, "$").keySet();
    assertThat(claims).containsExactlyInAnyOrder("sub", "jti", "iat", "exp");
    long iat = ((Number) JsonPath.read(payload, "$.iat")).longValue();
    long exp = ((Number) JsonPath.read(payload, "$.exp")).longValue();
    assertThat(exp - iat).isEqualTo(30 * 60);
  }

  @Test
  void aMissingTokenIs40101WithATraceId() throws Exception {
    assertError(me(null), 401, 40101);
  }

  // ------------------------------------------------------------------ 公开接口不看令牌头（ADR 0016 I3）

  /** 一个已经过期的、签名有效的 access token。 */
  private String expiredToken(long userId) {
    Clock twoHoursAgo = Clock.fixed(Instant.now().minus(Duration.ofHours(2)), ZoneOffset.UTC);
    return new JwtService(props, twoHoursAgo).issueAccessToken(userId).value();
  }

  private MvcResult postWithHeader(String path, String authorization, Object body)
      throws Exception {
    return mvc.perform(
            post(path)
                .header("Authorization", authorization)
                .contentType(MediaType.APPLICATION_JSON)
                .content(new tools.jackson.databind.json.JsonMapper().writeValueAsString(body)))
        .andReturn();
  }

  @Test
  void loggingInWorksEvenWhenTheRequestCarriesAnExpiredOrGarbageTokenHeader() throws Exception {
    long id = createUser("alice", "correct-horse", "MEMBER", true);
    Map<String, String> credentials = Map.of("username", "alice", "password", "correct-horse");

    for (String header :
        new String[] {
          "Bearer " + expiredToken(id), "Bearer not-a-jwt", "Bearer a.b.c", "Bearer "
        }) {
      MvcResult result = postWithHeader("/api/v1/auth/login", header, credentials);
      assertThat(result.getResponse().getStatus()).as(header).isEqualTo(200);
    }
  }

  @Test
  void refreshingWorksWhenTheFrontendSendsTheExpiredAccessTokenToo() throws Exception {
    long id = createUser("alice", "correct-horse", "MEMBER", true);
    String refresh = read(login("alice", "correct-horse"), "$.data.refreshToken");

    MvcResult result =
        postWithHeader(
            "/api/v1/auth/refresh", "Bearer " + expiredToken(id), Map.of("refreshToken", refresh));

    assertThat(result.getResponse().getStatus()).isEqualTo(200);
    assertThat(read(result, "$.data.accessToken")).isNotBlank();
  }

  @Test
  void aBadTokenHeaderStillStopsEveryRequestThatIsNotPublic() throws Exception {
    long id = createUser("alice", "correct-horse", "MEMBER", true);

    assertError(me("not-a-jwt"), 401, 40101);
    assertError(me(expiredToken(id)), 401, 40102);
    // logout 需要登录：带着过期的头不行
    assertThat(
            postWithHeader(
                    "/api/v1/auth/logout",
                    "Bearer " + expiredToken(id),
                    Map.of("refreshToken", "x"))
                .getResponse()
                .getStatus())
        .isEqualTo(401);
  }

  @Test
  void onlyThePostMethodOfLoginIsExemptNotTheOtherMethods() throws Exception {
    MvcResult result =
        mvc.perform(get("/api/v1/auth/login").header("Authorization", "Bearer not-a-jwt"))
            .andReturn();

    // GET 不是公开的：令牌头照常被验证，坏令牌得到 401（而不是 405）
    assertError(result, 401, 40101);
  }

  @Test
  void theHealthEndpointAndTheDocsIgnoreABadTokenHeader() throws Exception {
    for (String path : new String[] {"/actuator/health", "/api/docs/openapi"}) {
      MvcResult result =
          mvc.perform(get(path).header("Authorization", "Bearer not-a-jwt")).andReturn();
      assertThat(result.getResponse().getStatus()).as(path).isEqualTo(200);
    }
  }

  @Test
  void aGarbageTokenIs40101() throws Exception {
    assertError(me("not-a-jwt"), 401, 40101);
    assertError(me("a.b.c"), 401, 40101);
  }

  @Test
  void anExpiredTokenIs40102() throws Exception {
    long id = createUser("alice", "correct-horse", "MEMBER", true);
    Clock twoHoursAgo = Clock.fixed(Instant.now().minus(Duration.ofHours(2)), ZoneOffset.UTC);
    String expired = new JwtService(props, twoHoursAgo).issueAccessToken(id).value();

    assertError(me(expired), 401, 40102);
  }

  @Test
  void aTokenThatExpiredOneSecondAgoIsAlreadyRejected() throws Exception {
    // 没有时钟偏差容忍：默认的 60 秒会让刚过期的 token 继续可用
    long id = createUser("alice", "correct-horse", "MEMBER", true);
    Clock past =
        Clock.fixed(Instant.now().minus(Duration.ofMinutes(30)).minusSeconds(1), ZoneOffset.UTC);
    String justExpired = new JwtService(props, past).issueAccessToken(id).value();

    assertError(me(justExpired), 401, 40102);
  }

  @Test
  void aTokenSignedWithAnotherKeyIs40101() throws Exception {
    long id = createUser("alice", "correct-horse", "ADMIN", true);
    SecurityProperties other =
        new SecurityProperties(
            "another-secret-0123456789abcdef0123456789", 30, 7, "admin", "", 5, 15);
    String forged = new JwtService(other, Clock.systemUTC()).issueAccessToken(id).value();

    assertError(me(forged), 401, 40101);
  }

  @Test
  void anUnsignedTokenWithAlgNoneIs40101() throws Exception {
    long id = createUser("alice", "correct-horse", "ADMIN", true);
    Base64.Encoder b64 = Base64.getUrlEncoder().withoutPadding();
    String header = b64.encodeToString("{\"alg\":\"none\",\"typ\":\"JWT\"}".getBytes());
    String body =
        b64.encodeToString(
            ("{\"sub\":\"" + id + "\",\"exp\":" + (Instant.now().getEpochSecond() + 3600) + "}")
                .getBytes());

    assertError(me(header + "." + body + "."), 401, 40101);
  }

  @Test
  void aTokenForAUserWhoDoesNotExistIs40101() throws Exception {
    String token = jwt.issueAccessToken(987_654_321L).value();
    assertError(me(token), 401, 40101);
  }

  @Test
  void aTokenWhoseSubjectIsNotAUserIdIs40101() throws Exception {
    // 签名和有效期都对，但 sub 不是数字
    var key = new SecretKeySpec(props.jwtSecret().getBytes(StandardCharsets.UTF_8), "HmacSHA256");
    var claims =
        JwtClaimsSet.builder()
            .subject("alice")
            .issuedAt(Instant.now())
            .expiresAt(Instant.now().plusSeconds(600))
            .build();
    String token =
        new NimbusJwtEncoder(new ImmutableSecret<>(key))
            .encode(JwtEncoderParameters.from(JwsHeader.with(MacAlgorithm.HS256).build(), claims))
            .getTokenValue();

    assertError(me(token), 401, 40101);
  }

  @Test
  void disablingAUserStopsTheirTokenImmediately() throws Exception {
    long id = createUser("alice", "correct-horse", "MEMBER", true);
    String token = accessTokenOf("alice", "correct-horse");
    assertThat(me(token).getResponse().getStatus()).isEqualTo(200);

    jdbc.update("UPDATE sys_user SET enabled = false WHERE id = ?", id);

    assertError(me(token), 401, 40101);
  }

  @Test
  void changingARoleTakesEffectImmediately() throws Exception {
    long id = createUser("alice", "correct-horse", "ADMIN", true);
    String token = accessTokenOf("alice", "correct-horse");
    assertThat(adminOnly(token).getResponse().getStatus()).isEqualTo(200);

    jdbc.update("UPDATE sys_user SET system_role = 'MEMBER' WHERE id = ?", id);

    assertError(adminOnly(token), 403, 40300);
    assertThat(read(me(token), "$.data.systemRole")).isEqualTo("MEMBER");
  }

  @Test
  void aMemberCannotCallAnAdminEndpoint() throws Exception {
    createUser("alice", "correct-horse", "MEMBER", true);
    MvcResult result = adminOnly(accessTokenOf("alice", "correct-horse"));
    assertError(result, 403, 40300);
    assertThat(read(result, "$.message")).isEqualTo("无权限");
  }

  @Test
  void anAdminCanCallAnAdminEndpoint() throws Exception {
    createUser("root", "correct-horse", "ADMIN", true);
    MvcResult result = adminOnly(accessTokenOf("root", "correct-horse"));
    assertThat(result.getResponse().getStatus()).isEqualTo(200);
    assertThat(read(result, "$.data")).isEqualTo("admin");
  }

  @Test
  void anUnknownPathNeedsALoginFirstSoItsExistenceIsNotRevealed() throws Exception {
    createUser("alice", "correct-horse", "MEMBER", true);
    assertError(mvc.perform(get("/api/v1/no-such-endpoint")).andReturn(), 401, 40101);

    MvcResult withToken =
        mvc.perform(
                get("/api/v1/no-such-endpoint")
                    .header("Authorization", "Bearer " + accessTokenOf("alice", "correct-horse")))
            .andReturn();
    assertThat(withToken.getResponse().getStatus()).isEqualTo(404);
  }

  @Test
  void healthIsPublicButOtherActuatorEndpointsAreNot() throws Exception {
    mvc.perform(get("/actuator/health")).andExpect(status().isOk());
    assertThat(mvc.perform(get("/actuator/info")).andReturn().getResponse().getStatus())
        .isEqualTo(401);
  }

  @Test
  void onlyPostIsPublicOnLoginAndRefresh() throws Exception {
    // 其它方法落到"其余全部要登录"：401，而不是穿过安全层后得到 405
    for (String path : List.of("/api/v1/auth/login", "/api/v1/auth/refresh")) {
      assertError(mvc.perform(get(path)).andReturn(), 401, 40101);
      assertError(mvc.perform(put(path)).andReturn(), 401, 40101);
      assertError(mvc.perform(delete(path)).andReturn(), 401, 40101);
    }
  }

  @Test
  void healthSubPathsArePublicToo() throws Exception {
    assertThat(mvc.perform(get("/actuator/health/db")).andReturn().getResponse().getStatus())
        .isNotEqualTo(401);
  }

  private MvcResult adminOnly(String bearer) throws Exception {
    return mvc.perform(get("/api/v1/_test/admin-only").header("Authorization", "Bearer " + bearer))
        .andReturn();
  }

  // ------------------------------------------------------------------ refresh token

  @Test
  void refreshRotatesTheTokenAndTheOldOneStopsWorking() throws Exception {
    createUser("alice", "correct-horse", "MEMBER", true);
    MvcResult first = login("alice", "correct-horse");
    String oldRefresh = read(first, "$.data.refreshToken");

    MvcResult second = refresh(oldRefresh);

    assertThat(second.getResponse().getStatus()).isEqualTo(200);
    String newRefresh = read(second, "$.data.refreshToken");
    assertThat(newRefresh).isNotEqualTo(oldRefresh);
    assertThat(me(read(second, "$.data.accessToken")).getResponse().getStatus()).isEqualTo(200);
    assertError(refresh(oldRefresh), 401, 40101); // 用过的不能再用
    assertThat(refresh(newRefresh).getResponse().getStatus()).isEqualTo(200);
  }

  @Test
  void anUnknownRefreshTokenIs40101() throws Exception {
    assertError(refresh("no-such-token"), 401, 40101);
  }

  @Test
  void theSameRefreshTokenUsedConcurrentlySucceedsOnlyOnce() throws Exception {
    createUser("alice", "correct-horse", "MEMBER", true);
    String token = read(login("alice", "correct-horse"), "$.data.refreshToken");

    int attempts = 8;
    ExecutorService pool = Executors.newFixedThreadPool(attempts);
    CountDownLatch start = new CountDownLatch(1);
    List<Future<Integer>> results = new ArrayList<>();
    for (int i = 0; i < attempts; i++) {
      results.add(
          pool.submit(() -> {
            start.await();
            return refresh(token).getResponse().getStatus();
          }));
    }
    start.countDown();
    int ok = 0;
    for (Future<Integer> f : results) {
      if (f.get(30, TimeUnit.SECONDS) == 200) {
        ok++;
      }
    }
    pool.shutdown();

    assertThat(ok).isEqualTo(1);
  }

  @Test
  void refreshForADisabledUserFailsAndRevokesAllTheirTokens() throws Exception {
    long id = createUser("alice", "correct-horse", "MEMBER", true);
    String first = read(login("alice", "correct-horse"), "$.data.refreshToken");
    String second = read(login("alice", "correct-horse"), "$.data.refreshToken");
    jdbc.update("UPDATE sys_user SET enabled = false WHERE id = ?", id);

    assertError(refresh(first), 401, 40101);

    // 第一次尝试就把这个用户的全部 refresh token 作废了，第二个还没用过也一样
    assertThat(redis.keys("refresh:*")).isEmpty();
    assertThat(redis.hasKey("user-refresh:" + id)).isFalse();
    assertError(refresh(second), 401, 40101);
  }

  @Test
  void redisHoldsOnlyTheDigestOfARefreshToken() throws Exception {
    createUser("alice", "correct-horse", "MEMBER", true);
    String token = read(login("alice", "correct-horse"), "$.data.refreshToken");

    Set<String> keys = redis.keys("*");
    assertThat(keys).isNotEmpty().noneMatch(k -> k.contains(token));
    for (String key : keys) {
      if ("string".equals(redis.type(key).code())) {
        assertThat(redis.opsForValue().get(key)).isNotEqualTo(token);
      }
    }
  }

  @Test
  void aRefreshTokenIsTheBase64UrlOf32RandomBytes() throws Exception {
    createUser("alice", "correct-horse", "MEMBER", true);
    String a = read(login("alice", "correct-horse"), "$.data.refreshToken");
    String b = read(login("alice", "correct-horse"), "$.data.refreshToken");
    assertThat(a).hasSize(43).matches("[A-Za-z0-9_-]+");
    assertThat(b).hasSize(43).isNotEqualTo(a);
  }

  @Test
  void theUsersTokenSetExpiresWithTheTokens() throws Exception {
    long id = createUser("alice", "correct-horse", "MEMBER", true);
    login("alice", "correct-horse");
    assertThat(redis.getExpire("user-refresh:" + id, TimeUnit.DAYS)).isBetween(6L, 7L);
  }

  @Test
  void failuresAreCountedWithinAWindowThatExpires() throws Exception {
    createUser("alice", "correct-horse", "MEMBER", true);
    login("alice", "wrong");
    String key = redis.keys("login:fail:*").iterator().next();
    assertThat(redis.getExpire(key, TimeUnit.SECONDS)).isBetween(14L * 60, 15L * 60);
  }

  @Test
  void lockingClearsTheFailureCounter() throws Exception {
    createUser("alice", "correct-horse", "MEMBER", true);
    for (int i = 0; i < 5; i++) {
      login("alice", "wrong-" + i);
    }
    assertThat(redis.keys("login:fail:*")).isEmpty();
    assertThat(redis.keys("login:lock:*")).hasSize(1);
  }

  @Test
  void refreshTokensExpireAfterTheConfiguredDays() throws Exception {
    createUser("alice", "correct-horse", "MEMBER", true);
    login("alice", "correct-horse");

    String key = redis.keys("refresh:*").iterator().next();
    assertThat(redis.getExpire(key, TimeUnit.DAYS)).isBetween(6L, 7L);
  }

  @Test
  void rotationLeavesOnlyTheNewDigestInTheUsersSet() throws Exception {
    long id = createUser("alice", "correct-horse", "MEMBER", true);
    String first = read(login("alice", "correct-horse"), "$.data.refreshToken");
    refresh(first);

    assertThat(redis.opsForSet().size("user-refresh:" + id)).isEqualTo(1L);
    assertThat(redis.keys("refresh:*")).hasSize(1);
  }

  @Test
  void theUsernameIsNeverPartOfARedisKey() throws Exception {
    createUser("alice", "correct-horse", "MEMBER", true);
    for (int i = 0; i < 5; i++) {
      login("alice", "wrong-" + i);
    }
    assertThat(redis.keys("login:*")).isNotEmpty().noneMatch(k -> k.contains("alice"));
  }

  @Test
  void aRefreshTokenOutlivesNothingAfterLogoutInTheUsersSet() throws Exception {
    long id = createUser("alice", "correct-horse", "MEMBER", true);
    MvcResult loggedIn = login("alice", "correct-horse");
    logout(read(loggedIn, "$.data.accessToken"), read(loggedIn, "$.data.refreshToken"));

    assertThat(redis.opsForSet().size("user-refresh:" + id)).isZero();
    assertThat(redis.keys("refresh:*")).isEmpty();
  }

  // ------------------------------------------------------------------ 登出

  @Test
  void logoutRevokesTheRefreshTokenAndIsIdempotent() throws Exception {
    createUser("alice", "correct-horse", "MEMBER", true);
    MvcResult loggedIn = login("alice", "correct-horse");
    String access = read(loggedIn, "$.data.accessToken");
    String refreshToken = read(loggedIn, "$.data.refreshToken");

    assertThat(logout(access, refreshToken).getResponse().getStatus()).isEqualTo(200);
    assertError(refresh(refreshToken), 401, 40101);
    // 重复登出、无效的 token 也是成功
    assertThat(logout(access, refreshToken).getResponse().getStatus()).isEqualTo(200);
    assertThat(logout(access, "never-issued").getResponse().getStatus()).isEqualTo(200);
  }

  @Test
  void logoutCannotRevokeSomeoneElsesRefreshToken() throws Exception {
    createUser("alice", "correct-horse", "MEMBER", true);
    createUser("bob", "correct-horse", "MEMBER", true);
    String aliceAccess = accessTokenOf("alice", "correct-horse");
    String bobRefresh = read(login("bob", "correct-horse"), "$.data.refreshToken");

    assertThat(logout(aliceAccess, bobRefresh).getResponse().getStatus()).isEqualTo(200);

    assertThat(refresh(bobRefresh).getResponse().getStatus()).isEqualTo(200);
  }

  @Test
  void logoutNeedsALogin() throws Exception {
    MvcResult result =
        mvc.perform(
                post("/api/v1/auth/logout")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("{\"refreshToken\":\"x\"}"))
            .andReturn();
    assertError(result, 401, 40101);
  }

  @Test
  void logoutDoesNotInvalidateTheAccessTokenBeforeItExpires() throws Exception {
    // 已知的边界（ADR 0009）：access token 最长 30 分钟内仍有效
    createUser("alice", "correct-horse", "MEMBER", true);
    MvcResult loggedIn = login("alice", "correct-horse");
    String access = read(loggedIn, "$.data.accessToken");
    logout(access, read(loggedIn, "$.data.refreshToken"));

    assertThat(me(access).getResponse().getStatus()).isEqualTo(200);
  }

  private MvcResult logout(String access, String refreshToken) throws Exception {
    return mvc.perform(
            post("/api/v1/auth/logout")
                .header("Authorization", "Bearer " + access)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"refreshToken\":\"" + refreshToken + "\"}"))
        .andReturn();
  }
}
