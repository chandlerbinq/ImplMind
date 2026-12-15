package com.implmind.server.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import com.implmind.server.ApiTestSupport;
import com.implmind.server.common.exception.BusinessException;
import com.implmind.server.common.exception.ErrorCode;
import com.implmind.server.user.dto.UpdateUserRequest;
import com.implmind.server.user.service.UserService;
import com.jayway.jsonpath.JsonPath;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.MvcResult;

/** 用户管理接口（ADR 0010）：仅 ADMIN；至少保留一个可用的管理员；禁用和重置密码的连带效果。 */
class UserManagementIntegrationTest extends ApiTestSupport {

  @Autowired UserService userService;

  private long rootId;
  private String admin;

  @BeforeEach
  void createAdmin() throws Exception {
    rootId = createUser("root", PASSWORD, "ADMIN", true);
    admin = accessTokenOf("root", PASSWORD);
  }

  // ------------------------------------------------------------------ 辅助

  private MvcResult list(String query) throws Exception {
    return getWith("/api/v1/users" + query, admin);
  }

  private MvcResult create(Map<String, Object> body) throws Exception {
    return send(post("/api/v1/users"), admin, body);
  }

  private Map<String, Object> newUser(String username) {
    Map<String, Object> m = new HashMap<>();
    m.put("username", username);
    m.put("password", "a-good-password");
    m.put("displayName", "Display " + username);
    m.put("systemRole", "MEMBER");
    return m;
  }

  @Test
  void textFieldsWithNulAreRefusedWithAValidationErrorNotAServerError() throws Exception {
    // PostgreSQL 的 text 里不能有 NUL（ADR 0016 S3）
    Map<String, Object> badName = newUser("nul1");
    badName.put("displayName", "A\u0000B");
    assertError(create(badName), 400, 40001);

    Map<String, Object> badEmail = newUser("nul2");
    badEmail.put("email", "a\u0000b@example.com");
    assertError(create(badEmail), 400, 40001);

    long id = jdbcUserId(create(newUser("nul3")));
    assertError(update(id, Map.of("displayName", "A\u0000B")), 400, 40001);
    assertError(update(id, Map.of("email", "a\u0000b@example.com")), 400, 40001);
    // 正常的多行、带 emoji 的显示名没问题
    assertThat(update(id, Map.of("displayName", "张三 😀")).getResponse().getStatus()).isEqualTo(200);
  }

  @Test
  void anEmailWithAnUnpairedSurrogateIsRefusedWithAValidationError() throws Exception {
    // @Email 自己会拒绝 NUL，却放行不成对的代理项；这一项只有 @CleanText 拦得住（ADR 0016 S3）。
    // 请求体用 JSON 转义写：把落单的代理项直接放进 Java 字符串，转成 UTF-8 字节时会被换成 "?"
    String create =
        "{\"username\":\"sur1\",\"password\":\"a-good-password\",\"displayName\":\"x\","
            + "\"email\":\"a\\ud800b@example.com\",\"systemRole\":\"MEMBER\"}";
    assertError(send(post("/api/v1/users"), admin, create), 400, 40001);

    long id = jdbcUserId(create(newUser("sur2")));
    assertError(
        send(put("/api/v1/users/" + id), admin, "{\"email\":\"a\\udc00b@example.com\"}"),
        400,
        40001);
  }

  private long jdbcUserId(MvcResult created) throws Exception {
    assertThat(created.getResponse().getStatus()).as(body(created)).isEqualTo(200);
    return Long.parseLong(read(created, "$.data.id"));
  }

  private MvcResult update(long id, Map<String, Object> body) throws Exception {
    return send(put("/api/v1/users/" + id), admin, body);
  }

  private MvcResult resetPassword(String bearer, long id, String newPassword) throws Exception {
    return send(
        post("/api/v1/users/" + id + "/reset-password"),
        bearer,
        Map.of("newPassword", newPassword));
  }

  // ------------------------------------------------------------------ 权限

  @Test
  void aMemberGets403OnEveryEndpointEvenWithAnInvalidBody() throws Exception {
    createUser("alice", PASSWORD, "MEMBER", true);
    String member = accessTokenOf("alice", PASSWORD);

    assertError(getWith("/api/v1/users", member), 403, 40300);
    assertError(send(post("/api/v1/users"), member, Map.of("username", "x")), 403, 40300);
    assertError(
        send(put("/api/v1/users/" + rootId), member, Map.of("systemRole", "bogus")), 403, 40300);
    assertError(resetPassword(member, rootId, "short"), 403, 40300);
    // 没有任何东西被改动
    assertThat(
            jdbc.queryForObject(
                "SELECT system_role FROM sys_user WHERE id = ?", String.class, rootId))
        .isEqualTo("ADMIN");
  }

  @Test
  void withoutALoginEveryEndpointIs401() throws Exception {
    assertError(getWith("/api/v1/users", null), 401, 40101);
    assertError(send(post("/api/v1/users"), null, newUser("x")), 401, 40101);
    assertError(send(put("/api/v1/users/" + rootId), null, Map.of("enabled", false)), 401, 40101);
    assertError(resetPassword(null, rootId, "a-good-password"), 401, 40101);
  }

  @Test
  void anAdminWhoWasDemotedLosesAccessImmediately() throws Exception {
    long second = createUser("second", PASSWORD, "ADMIN", true);
    String secondToken = accessTokenOf("second", PASSWORD);
    assertThat(getWith("/api/v1/users", secondToken).getResponse().getStatus()).isEqualTo(200);

    assertThat(update(second, Map.of("systemRole", "MEMBER")).getResponse().getStatus())
        .isEqualTo(200);

    assertError(getWith("/api/v1/users", secondToken), 403, 40300);
  }

  // ------------------------------------------------------------------ 列表

  @Test
  void listIsPagedInIdOrderWithoutPasswordHashes() throws Exception {
    for (int i = 1; i <= 25; i++) {
      createUser(String.format("user%02d", i), PASSWORD, "MEMBER", true);
    }

    MvcResult page1 = list("?page=1&size=10");
    assertThat(page1.getResponse().getStatus()).isEqualTo(200);
    assertThat(read(page1, "$.data.total")).isEqualTo("26");
    assertThat(read(page1, "$.data.page")).isEqualTo("1");
    assertThat(read(page1, "$.data.size")).isEqualTo("10");
    assertThat(JsonPath.<List<?>>read(body(page1), "$.data.items")).hasSize(10);
    assertThat(read(page1, "$.data.items[0].username")).isEqualTo("root");
    assertThat(read(page1, "$.data.items[1].username")).isEqualTo("user01");

    MvcResult page3 = list("?page=3&size=10");
    assertThat(read(page3, "$.data.page")).isEqualTo("3");
    assertThat(read(page3, "$.data.size")).isEqualTo("10"); // 最后一页不满，size 仍是请求的 10
    assertThat(JsonPath.<List<?>>read(body(page3), "$.data.items")).hasSize(6);
    assertThat(read(page3, "$.data.items[5].username")).isEqualTo("user25");

    List<Integer> idsAsNumbers = new ArrayList<>();
    List<String> ids = JsonPath.read(body(list("?size=100")), "$.data.items[*].id");
    ids.forEach(id -> idsAsNumbers.add(Integer.parseInt(id)));
    assertThat(idsAsNumbers).isSorted();
  }

  @Test
  void listUsesPageOneSizeTwentyByDefault() throws Exception {
    for (int i = 1; i <= 25; i++) {
      createUser("u" + i, PASSWORD, "MEMBER", true);
    }
    MvcResult result = list("");
    assertThat(read(result, "$.data.size")).isEqualTo("20");
    assertThat(read(result, "$.data.page")).isEqualTo("1");
    assertThat(JsonPath.<List<?>>read(body(result), "$.data.items")).hasSize(20);
  }

  @Test
  void listItemsHaveExactlyTheDocumentedFieldsAndStringIds() throws Exception {
    MvcResult result = list("");
    Map<String, Object> item = JsonPath.read(body(result), "$.data.items[0]");
    assertThat(item.keySet())
        .containsExactlyInAnyOrder(
            "id",
            "username",
            "displayName",
            "email",
            "systemRole",
            "enabled",
            "lastLoginAt",
            "createdAt");
    assertThat(item.get("id")).isInstanceOf(String.class).isEqualTo(Long.toString(rootId));
    assertThat(item.get("enabled")).isEqualTo(true);
    assertThat(body(result)).doesNotContain("password").doesNotContain("$2");
  }

  @Test
  void listShowsWhetherEachUserIsEnabled() throws Exception {
    createUser("off", PASSWORD, "MEMBER", false);
    MvcResult result = list("");
    assertThat(read(result, "$.data.items[0].enabled")).isEqualTo("true");
    assertThat(read(result, "$.data.items[1].username")).isEqualTo("off");
    assertThat(read(result, "$.data.items[1].enabled")).isEqualTo("false");
  }

  @Test
  void listShowsWhenAUserLastLoggedIn() throws Exception {
    createUser("alice", PASSWORD, "MEMBER", true);
    assertThat(read(list(""), "$.data.items[1].lastLoginAt")).isEqualTo("null");
    login("alice", PASSWORD);
    String stamp = read(list(""), "$.data.items[1].lastLoginAt");
    assertThat(stamp).matches("\\d{4}-\\d{2}-\\d{2}T.*(Z|[+-]\\d{2}:\\d{2})");
  }

  @Test
  void listRejectsBadPaging() throws Exception {
    for (String query :
        List.of("?page=0", "?size=0", "?size=101", "?page=-1", "?page=abc", "?size=1.5")) {
      MvcResult result = list(query);
      assertThat(result.getResponse().getStatus()).as(query).isEqualTo(400);
      assertThat(read(result, "$.code")).as(query).isEqualTo("40001");
    }
    assertThat(list("?size=100").getResponse().getStatus()).isEqualTo(200);
    assertThat(list("?size=1").getResponse().getStatus()).isEqualTo(200);
  }

  @Test
  void aPageBeyondTheEndIsEmptyButStillReportsTheTotal() throws Exception {
    MvcResult result = list("?page=999&size=10");
    assertThat(JsonPath.<List<?>>read(body(result), "$.data.items")).isEmpty();
    assertThat(read(result, "$.data.total")).isEqualTo("1");
  }

  // ------------------------------------------------------------------ 创建

  @Test
  void createReturnsTheUserAndTheNewAccountCanLogIn() throws Exception {
    Map<String, Object> request = newUser("alice");
    request.put("displayName", "  Alice Zhang  ");
    request.put("email", "alice@example.com");

    MvcResult result = create(request);

    assertThat(result.getResponse().getStatus()).isEqualTo(200);
    assertThat(read(result, "$.data.username")).isEqualTo("alice");
    assertThat(read(result, "$.data.displayName")).isEqualTo("Alice Zhang");
    assertThat(read(result, "$.data.email")).isEqualTo("alice@example.com");
    assertThat(read(result, "$.data.systemRole")).isEqualTo("MEMBER");
    assertThat(read(result, "$.data.enabled")).isEqualTo("true");
    assertThat(read(result, "$.data.createdAt")).isNotEqualTo("null");
    assertThat(body(result)).doesNotContain("a-good-password");
    assertThat(login("alice", "a-good-password").getResponse().getStatus()).isEqualTo(200);
    assertThat(
            jdbc.queryForObject(
                "SELECT password_hash FROM sys_user WHERE username = 'alice'", String.class))
        .startsWith("$2");
  }

  @Test
  void createCanMakeAnotherAdmin() throws Exception {
    Map<String, Object> request = newUser("boss");
    request.put("systemRole", "ADMIN");
    assertThat(read(create(request), "$.data.systemRole")).isEqualTo("ADMIN");
    String token = accessTokenOf("boss", "a-good-password");
    assertThat(getWith("/api/v1/users", token).getResponse().getStatus()).isEqualTo(200);
  }

  @Test
  void anEmptyEmailIsStoredAsNullAndAWhitespaceOnlyOneIsRejected() throws Exception {
    Map<String, Object> request = newUser("alice");
    request.put("email", "");
    assertThat(read(create(request), "$.data.email")).isEqualTo("null");
    assertThat(
            jdbc.queryForObject(
                "SELECT email FROM sys_user WHERE username = 'alice'", String.class))
        .isNull();

    Map<String, Object> padded = newUser("carol");
    padded.put("email", " carol@example.com ");
    assertError400(create(padded), "email");

    Map<String, Object> blank = newUser("bob");
    blank.put("email", "   ");
    assertError400(create(blank), "email");
  }

  @Test
  void aDuplicateUsernameIs409With40903ButADifferentCaseIsADifferentAccount() throws Exception {
    assertThat(create(newUser("alice")).getResponse().getStatus()).isEqualTo(200);

    MvcResult duplicate = create(newUser("alice"));
    assertError(duplicate, 409, 40903);
    assertThat(read(duplicate, "$.message")).isEqualTo("用户名已存在");

    assertThat(create(newUser("Alice")).getResponse().getStatus()).isEqualTo(200);
    assertThat(jdbc.queryForObject("SELECT count(*) FROM sys_user", Integer.class)).isEqualTo(3);
  }

  @Test
  void theInitialAdminsUsernameCannotBeTakenAgain() throws Exception {
    assertError(create(newUser("root")), 409, 40903);
  }

  @Test
  void creatingTheSameUsernameConcurrentlySucceedsExactlyOnce() throws Exception {
    int attempts = 6;
    ExecutorService pool = Executors.newFixedThreadPool(attempts);
    CountDownLatch start = new CountDownLatch(1);
    List<Future<Integer>> results = new ArrayList<>();
    for (int i = 0; i < attempts; i++) {
      results.add(
          pool.submit(() -> {
            start.await();
            return create(newUser("racer")).getResponse().getStatus();
          }));
    }
    start.countDown();
    List<Integer> statuses = new ArrayList<>();
    for (Future<Integer> f : results) {
      statuses.add(f.get(30, TimeUnit.SECONDS));
    }
    pool.shutdown();

    assertThat(statuses).filteredOn(s -> s == 200).hasSize(1);
    assertThat(statuses).filteredOn(s -> s == 409).hasSize(attempts - 1); // 没有 500
  }

  @Test
  void createRejectsInvalidUsernames() throws Exception {
    for (String bad :
        new String[] {"", "has space", "中文名", "a/b", "semi;colon", "new\nline", "n".repeat(65)}) {
      Map<String, Object> request = newUser("ok");
      request.put("username", bad);
      assertError400(create(request), "username");
    }
    Map<String, Object> missing = newUser("ok");
    missing.remove("username");
    assertError400(create(missing), "username");
  }

  @Test
  void createAcceptsTheAllowedUsernameCharactersAndTheMaximumLength() throws Exception {
    for (String ok : new String[] {"a", "A_b.c-d@example", "x".repeat(64)}) {
      Map<String, Object> request = newUser("ok");
      request.put("username", ok);
      assertThat(create(request).getResponse().getStatus()).as(ok).isEqualTo(200);
    }
  }

  @Test
  void createRejectsPasswordsOutsideTheByteRangeWithoutEchoingThem() throws Exception {
    for (String bad : new String[] {"short1!", "x".repeat(73), "密".repeat(25)}) {
      Map<String, Object> request = newUser("alice");
      request.put("password", bad);
      MvcResult result = create(request);
      assertError400(result, "password");
      assertThat(read(result, "$.message")).doesNotContain(bad);
    }
    Map<String, Object> missing = newUser("alice");
    missing.remove("password");
    assertError400(create(missing), "password");

    for (String ok : new String[] {"x".repeat(8), "x".repeat(72), "密".repeat(24)}) {
      Map<String, Object> request = newUser("p" + ok.length() + ok.codePointAt(0));
      request.put("password", ok);
      assertThat(create(request).getResponse().getStatus()).as("长度 " + ok.length()).isEqualTo(200);
    }
  }

  @Test
  void createRejectsBadRolesEmailsAndDisplayNames() throws Exception {
    for (String role : new String[] {"admin", "SUPERUSER", "", "ADMIN,MEMBER"}) {
      Map<String, Object> request = newUser("alice");
      request.put("systemRole", role);
      assertError400(create(request), "systemRole");
    }
    Map<String, Object> noRole = newUser("alice");
    noRole.remove("systemRole");
    assertError400(create(noRole), "systemRole");

    Map<String, Object> badEmail = newUser("alice");
    badEmail.put("email", "not-an-email");
    assertError400(create(badEmail), "email");

    Map<String, Object> longEmail = newUser("alice");
    longEmail.put("email", "a".repeat(250) + "@x.com");
    assertError400(create(longEmail), "email");

    for (String name : new String[] {"", "   ", "n".repeat(101)}) {
      Map<String, Object> request = newUser("alice");
      request.put("displayName", name);
      assertError400(create(request), "displayName");
    }
    assertThat(jdbc.queryForObject("SELECT count(*) FROM sys_user", Integer.class)).isEqualTo(1);
  }

  @Test
  void aMalformedBodyIs400() throws Exception {
    MvcResult result = send(post("/api/v1/users"), admin, "{not json");
    assertThat(result.getResponse().getStatus()).isEqualTo(400);
    assertThat(read(result, "$.code")).isEqualTo("40001");
  }

  private void assertError400(MvcResult result, String field) throws Exception {
    assertThat(result.getResponse().getStatus()).as(body(result)).isEqualTo(400);
    assertThat(read(result, "$.code")).isEqualTo("40001");
    assertThat(read(result, "$.message")).contains(field);
  }

  // ------------------------------------------------------------------ 修改

  @Test
  void updateChangesOnlyTheFieldsThatWereSent() throws Exception {
    long id = createUser("alice", PASSWORD, "MEMBER", true);
    jdbc.update("UPDATE sys_user SET email = 'old@example.com' WHERE id = ?", id);

    MvcResult result = update(id, Map.of("displayName", "  New Name "));

    assertThat(result.getResponse().getStatus()).isEqualTo(200);
    assertThat(read(result, "$.data.displayName")).isEqualTo("New Name");
    assertThat(read(result, "$.data.email")).isEqualTo("old@example.com");
    assertThat(read(result, "$.data.systemRole")).isEqualTo("MEMBER");
    assertThat(read(result, "$.data.enabled")).isEqualTo("true");
    assertThat(read(result, "$.data.username")).isEqualTo("alice");
  }

  @Test
  void updateCanSetAndClearTheEmail() throws Exception {
    long id = createUser("alice", PASSWORD, "MEMBER", true);
    assertThat(read(update(id, Map.of("email", "new@example.com")), "$.data.email"))
        .isEqualTo("new@example.com");
    assertThat(read(update(id, Map.of("email", "")), "$.data.email")).isEqualTo("null");
    assertThat(jdbc.queryForObject("SELECT email FROM sys_user WHERE id = ?", String.class, id))
        .isNull();
  }

  @Test
  void anEmptyUpdateChangesNothing() throws Exception {
    long id = createUser("alice", PASSWORD, "MEMBER", true);
    MvcResult result = update(id, Map.of());
    assertThat(result.getResponse().getStatus()).isEqualTo(200);
    assertThat(read(result, "$.data.username")).isEqualTo("alice");
  }

  @Test
  void updateCannotChangeTheUsernameOrThePasswordHash() throws Exception {
    long id = createUser("alice", PASSWORD, "MEMBER", true);
    String before =
        jdbc.queryForObject("SELECT password_hash FROM sys_user WHERE id = ?", String.class, id);

    update(
        id,
        Map.of(
            "username", "mallory", "passwordHash", "x", "password", "new-password-1", "id", 999));

    assertThat(jdbc.queryForObject("SELECT username FROM sys_user WHERE id = ?", String.class, id))
        .isEqualTo("alice");
    assertThat(
            jdbc.queryForObject(
                "SELECT password_hash FROM sys_user WHERE id = ?", String.class, id))
        .isEqualTo(before);
  }

  @Test
  void updateOfAnUnknownUserIs404() throws Exception {
    MvcResult result = update(987_654_321L, Map.of("displayName", "x"));
    assertError(result, 404, 40400);
    assertThat(read(result, "$.message")).isEqualTo("用户不存在");
  }

  @Test
  void updateRejectsBadValues() throws Exception {
    long id = createUser("alice", PASSWORD, "MEMBER", true);
    assertError400(update(id, Map.of("systemRole", "admin")), "systemRole");
    assertError400(update(id, Map.of("email", "nope")), "email");
    assertError400(update(id, Map.of("displayName", "   ")), "displayName");
    assertError400(update(id, Map.of("displayName", "n".repeat(101))), "displayName");
    assertError400(send(put("/api/v1/users/" + id), admin, "{\"enabled\":\"maybe\"}"), "");
    assertError400(send(put("/api/v1/users/abc"), admin, Map.of("enabled", true)), "");
  }

  @Test
  void aRoleChangeTakesEffectOnTheUsersExistingToken() throws Exception {
    long id = createUser("alice", PASSWORD, "MEMBER", true);
    String token = accessTokenOf("alice", PASSWORD);
    assertError(getWith("/api/v1/users", token), 403, 40300);

    update(id, Map.of("systemRole", "ADMIN"));

    assertThat(getWith("/api/v1/users", token).getResponse().getStatus()).isEqualTo(200);
  }

  @Test
  void disablingAUserKillsTheirTokensAtOnceAndEnablingBringsBackLogin() throws Exception {
    long id = createUser("alice", PASSWORD, "MEMBER", true);
    MvcResult loggedIn = login("alice", PASSWORD);
    String access = read(loggedIn, "$.data.accessToken");
    String refresh = read(loggedIn, "$.data.refreshToken");
    login("alice", PASSWORD); // 第二个会话
    assertThat(redis.opsForSet().size("user-refresh:" + id)).isEqualTo(2L);

    assertThat(update(id, Map.of("enabled", false)).getResponse().getStatus()).isEqualTo(200);

    assertError(getWith("/api/v1/auth/me", access), 401, 40101);
    assertThat(redis.hasKey("user-refresh:" + id)).isFalse();
    assertThat(redis.keys("refresh:*")).hasSize(1); // 只剩 root 自己的那个
    assertError(login("alice", PASSWORD), 401, 40103);
    assertError(
        send(post("/api/v1/auth/refresh"), null, Map.of("refreshToken", refresh)), 401, 40101);

    update(id, Map.of("enabled", true));
    assertThat(login("alice", PASSWORD).getResponse().getStatus()).isEqualTo(200);
  }

  @Test
  void aFailedDisableDoesNotRevokeTheUsersTokens() throws Exception {
    // 事务回滚了就不该作废 refresh token（ADR 0010）：最后一个管理员禁用失败，他的 token 还在
    String refresh = read(login("root", PASSWORD), "$.data.refreshToken");

    assertError(update(rootId, Map.of("enabled", false)), 409, 40904);

    assertThat(
            send(post("/api/v1/auth/refresh"), null, Map.of("refreshToken", refresh))
                .getResponse()
                .getStatus())
        .isEqualTo(200);
  }

  @Test
  void enablingOrEditingDoesNotRevokeTokens() throws Exception {
    long id = createUser("alice", PASSWORD, "MEMBER", true);
    login("alice", PASSWORD);

    update(id, Map.of("displayName", "Changed", "enabled", true));

    assertThat(redis.opsForSet().size("user-refresh:" + id)).isEqualTo(1L);
  }

  // ------------------------------------------------------------------ 至少保留一个可用的管理员

  @Test
  void theOnlyAdminCannotBeDemotedOrDisabled() throws Exception {
    assertError(update(rootId, Map.of("systemRole", "MEMBER")), 409, 40904);
    assertError(update(rootId, Map.of("enabled", false)), 409, 40904);
    assertError(update(rootId, Map.of("systemRole", "MEMBER", "enabled", false)), 409, 40904);
    assertThat(jdbc.queryForMap("SELECT system_role, enabled FROM sys_user WHERE id = ?", rootId))
        .containsEntry("system_role", "ADMIN")
        .containsEntry("enabled", true);
  }

  @Test
  void theOnlyAdminMayStillChangeOtherFields() throws Exception {
    MvcResult result =
        update(rootId, Map.of("displayName", "Root", "systemRole", "ADMIN", "enabled", true));
    assertThat(result.getResponse().getStatus()).isEqualTo(200);
  }

  @Test
  void withTwoAdminsOneMayBeDemotedOrDisabledButNotBoth() throws Exception {
    long second = createUser("second", PASSWORD, "ADMIN", true);

    assertThat(update(second, Map.of("systemRole", "MEMBER")).getResponse().getStatus())
        .isEqualTo(200);

    assertError(update(rootId, Map.of("enabled", false)), 409, 40904);
  }

  @Test
  void aDisabledAdminDoesNotCountAsAvailable() throws Exception {
    createUser("dormant", PASSWORD, "ADMIN", false); // 还是 ADMIN，但被禁用
    assertError(update(rootId, Map.of("systemRole", "MEMBER")), 409, 40904);
    assertError(update(rootId, Map.of("enabled", false)), 409, 40904);
  }

  @Test
  void anAdminMayDisableHimselfWhenAnotherEnabledAdminExists() throws Exception {
    createUser("second", PASSWORD, "ADMIN", true);
    assertThat(update(rootId, Map.of("enabled", false)).getResponse().getStatus()).isEqualTo(200);
  }

  @Test
  void demotingOrDisablingAMemberNeverTouchesTheAdminRule() throws Exception {
    long id = createUser("alice", PASSWORD, "MEMBER", true);
    assertThat(update(id, Map.of("enabled", false)).getResponse().getStatus()).isEqualTo(200);
    assertThat(update(id, Map.of("systemRole", "MEMBER")).getResponse().getStatus()).isEqualTo(200);
  }

  @Test
  void demotingADisabledAdminIsAlwaysAllowedBecauseItWasNeverAvailable() throws Exception {
    long dormant = createUser("dormant", PASSWORD, "ADMIN", false);
    // root 是唯一启用的管理员，但被降级的是一个本来就不可用的管理员
    assertThat(update(dormant, Map.of("systemRole", "MEMBER")).getResponse().getStatus())
        .isEqualTo(200);
  }

  @Test
  void promotingADisabledAdminBackIsAllowed() throws Exception {
    long dormant = createUser("dormant", PASSWORD, "ADMIN", false);
    assertThat(update(dormant, Map.of("enabled", true)).getResponse().getStatus()).isEqualTo(200);
  }

  @Test
  void twoAdminsDemotingEachOtherAtTheSameTimeNeverLeaveTheSystemWithoutOne() throws Exception {
    // 直接调用服务，绕开登录：这样两个请求一定同时进入检查，不会因为角色已变而在前面被 403 拦下
    for (int round = 0; round < 8; round++) {
      jdbc.update("DELETE FROM sys_user WHERE username IN ('a', 'b')");
      long a = createUser("a", PASSWORD, "ADMIN", true);
      long b = createUser("b", PASSWORD, "ADMIN", true);
      jdbc.update("UPDATE sys_user SET enabled = false WHERE id = ?", rootId); // 只留 a、b

      ExecutorService pool = Executors.newFixedThreadPool(2);
      CountDownLatch start = new CountDownLatch(1);
      List<Future<String>> results = new ArrayList<>();
      for (long target : new long[] {a, b}) {
        results.add(
            pool.submit(() -> {
              start.await();
              try {
                userService.update(target, new UpdateUserRequest(null, null, "MEMBER", null));
                return "ok";
              } catch (BusinessException e) {
                return e.errorCode().name();
              }
            }));
      }
      start.countDown();
      List<String> outcomes = new ArrayList<>();
      for (Future<String> f : results) {
        outcomes.add(f.get(30, TimeUnit.SECONDS));
      }
      pool.shutdown();

      assertThat(outcomes)
          .as("第 " + round + " 轮")
          .containsExactlyInAnyOrder("ok", ErrorCode.LAST_ADMIN.name());
      assertThat(
              jdbc.queryForObject(
                  "SELECT count(*) FROM sys_user WHERE system_role = 'ADMIN' AND enabled",
                  Integer.class))
          .isEqualTo(1);
      jdbc.update("UPDATE sys_user SET enabled = true WHERE id = ?", rootId);
    }
  }

  // ------------------------------------------------------------------ 重置密码

  @Test
  void resetPasswordReplacesThePasswordAndForcesANewLogin() throws Exception {
    long id = createUser("alice", PASSWORD, "MEMBER", true);
    MvcResult loggedIn = login("alice", PASSWORD);
    String access = read(loggedIn, "$.data.accessToken");
    String refresh = read(loggedIn, "$.data.refreshToken");

    MvcResult result = resetPassword(admin, id, "brand-new-password");

    assertThat(result.getResponse().getStatus()).isEqualTo(200);
    assertThat(body(result)).doesNotContain("brand-new-password");
    assertError(login("alice", PASSWORD), 401, 40103);
    assertThat(login("alice", "brand-new-password").getResponse().getStatus()).isEqualTo(200);
    // 旧会话的 refresh token 作废；access token 最长还有 30 分钟（ADR 0009 的已知边界）
    assertError(
        send(post("/api/v1/auth/refresh"), null, Map.of("refreshToken", refresh)), 401, 40101);
    assertThat(getWith("/api/v1/auth/me", access).getResponse().getStatus()).isEqualTo(200);
  }

  @Test
  void resetPasswordClearsALoginLock() throws Exception {
    long id = createUser("alice", PASSWORD, "MEMBER", true);
    for (int i = 0; i < 5; i++) {
      login("alice", "wrong-" + i);
    }
    assertError(login("alice", PASSWORD), 429, 42900);

    resetPassword(admin, id, "brand-new-password");

    assertThat(login("alice", "brand-new-password").getResponse().getStatus()).isEqualTo(200);
    assertThat(redis.keys("login:*")).isEmpty();
  }

  @Test
  void resetPasswordClearsOnlyThatUsersFailureCounter() throws Exception {
    long alice = createUser("alice", PASSWORD, "MEMBER", true);
    createUser("bob", PASSWORD, "MEMBER", true);
    login("alice", "wrong");
    login("bob", "wrong");
    assertThat(redis.keys("login:fail:*")).hasSize(2);

    resetPassword(admin, alice, "brand-new-password");

    assertThat(redis.keys("login:fail:*")).hasSize(1);
  }

  @Test
  void resetPasswordStoresABCryptHash() throws Exception {
    long id = createUser("alice", PASSWORD, "MEMBER", true);
    resetPassword(admin, id, "brand-new-password");
    String hash =
        jdbc.queryForObject("SELECT password_hash FROM sys_user WHERE id = ?", String.class, id);
    assertThat(hash).startsWith("$2").doesNotContain("brand-new-password");
    assertThat(encoder.matches("brand-new-password", hash)).isTrue();
  }

  @Test
  void anAdminCanResetHisOwnPasswordAndHisOtherSessionsEnd() throws Exception {
    String refresh = read(login("root", PASSWORD), "$.data.refreshToken");

    assertThat(resetPassword(admin, rootId, "my-new-password-1").getResponse().getStatus())
        .isEqualTo(200);

    assertError(
        send(post("/api/v1/auth/refresh"), null, Map.of("refreshToken", refresh)), 401, 40101);
    assertThat(login("root", "my-new-password-1").getResponse().getStatus()).isEqualTo(200);
  }

  @Test
  void resetPasswordWorksOnADisabledUserToo() throws Exception {
    long id = createUser("alice", PASSWORD, "MEMBER", false);
    assertThat(resetPassword(admin, id, "brand-new-password").getResponse().getStatus())
        .isEqualTo(200);
    update(id, Map.of("enabled", true));
    assertThat(login("alice", "brand-new-password").getResponse().getStatus()).isEqualTo(200);
  }

  @Test
  void resetPasswordRejectsAWeakPasswordAndChangesNothing() throws Exception {
    long id = createUser("alice", PASSWORD, "MEMBER", true);
    String before =
        jdbc.queryForObject("SELECT password_hash FROM sys_user WHERE id = ?", String.class, id);
    for (String bad : new String[] {"short1!", "x".repeat(73)}) {
      MvcResult result = resetPassword(admin, id, bad);
      assertError400(result, "newPassword");
      assertThat(read(result, "$.message")).doesNotContain(bad);
    }
    assertError400(
        send(post("/api/v1/users/" + id + "/reset-password"), admin, Map.of()), "newPassword");
    assertThat(
            jdbc.queryForObject(
                "SELECT password_hash FROM sys_user WHERE id = ?", String.class, id))
        .isEqualTo(before);
    assertThat(login("alice", PASSWORD).getResponse().getStatus()).isEqualTo(200);
  }

  @Test
  void resetPasswordOfAnUnknownUserIs404() throws Exception {
    assertError(resetPassword(admin, 987_654_321L, "brand-new-password"), 404, 40400);
  }

  @Test
  void theUserListNeverShowsAResetPassword() throws Exception {
    long id = createUser("alice", PASSWORD, "MEMBER", true);
    resetPassword(admin, id, "brand-new-password");
    assertThat(body(list(""))).doesNotContain("brand-new-password").doesNotContain("$2");
  }
}
