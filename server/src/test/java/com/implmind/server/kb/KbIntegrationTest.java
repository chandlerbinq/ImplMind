package com.implmind.server.kb;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import com.implmind.server.ApiTestSupport;
import com.implmind.server.common.exception.BusinessException;
import com.implmind.server.common.exception.ErrorCode;
import com.implmind.server.kb.mapper.KbMemberMapper;
import com.implmind.server.kb.mapper.KnowledgeBaseMapper;
import com.implmind.server.kb.service.KbAccessCache;
import com.implmind.server.kb.service.KbAccessService;
import com.implmind.server.security.AuthUser;
import com.jayway.jsonpath.JsonPath;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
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

/** 知识库、成员和权限判断（ADR 0011）。 */
class KbIntegrationTest extends ApiTestSupport {

  @Autowired KbAccessService access;
  @Autowired KbAccessCache cache;
  @Autowired KbMemberMapper members;
  @Autowired KnowledgeBaseMapper knowledgeBases;

  private long rootId;
  private long mgrId;
  private long viewerId;
  private long outsiderId;
  private String admin;
  private String mgr;
  private String viewer;
  private String outsider;
  private long kb; // mgr 是 MANAGER，viewer 是 VIEWER，outsider 不是成员

  @BeforeEach
  void setUpUsersAndKb() throws Exception {
    rootId = createUser("root", PASSWORD, "ADMIN", true);
    mgrId = createUser("mgr", PASSWORD, "MEMBER", true);
    viewerId = createUser("viewer", PASSWORD, "MEMBER", true);
    outsiderId = createUser("outsider", PASSWORD, "MEMBER", true);
    kb = createKb("Main");
    addMember(kb, mgrId, "MANAGER");
    addMember(kb, viewerId, "VIEWER");
    admin = accessTokenOf("root", PASSWORD);
    mgr = accessTokenOf("mgr", PASSWORD);
    viewer = accessTokenOf("viewer", PASSWORD);
    outsider = accessTokenOf("outsider", PASSWORD);
  }

  // ------------------------------------------------------------------ 辅助

  private long createKb(String name) {
    return jdbc.queryForObject(
        "INSERT INTO knowledge_base (name, created_by) VALUES (?, ?) RETURNING id",
        Long.class,
        name,
        rootId);
  }

  private void addMember(long kbId, long userId, String role) {
    jdbc.update(
        "INSERT INTO kb_member (kb_id, user_id, role) VALUES (?, ?, ?)", kbId, userId, role);
  }

  private MvcResult listKbs(String token, String query) throws Exception {
    return getWith("/api/v1/kbs" + query, token);
  }

  private List<String> kbNames(String token) throws Exception {
    return JsonPath.read(body(listKbs(token, "?size=100")), "$.data.items[*].name");
  }

  private MvcResult updateKb(String token, long id, Map<String, Object> body) throws Exception {
    return send(put("/api/v1/kbs/" + id), token, body);
  }

  @Test
  void textFieldsWithNulAreRefusedWithAValidationErrorNotAServerError() throws Exception {
    // PostgreSQL 的 text 里不能有 NUL（ADR 0016 S3）
    for (String field : new String[] {"name", "description", "customerName"}) {
      Map<String, Object> body = new java.util.HashMap<>(Map.of("name", "ok"));
      body.put(field, "a\u0000b");
      assertError(createKbVia(admin, body), 400, 40001);
    }
    long id = Long.parseLong(read(createKbVia(admin, Map.of("name", "正常")), "$.data.id"));
    for (String field : new String[] {"name", "description", "customerName"}) {
      assertError(updateKb(admin, id, Map.of(field, "a\u0000b")), 400, 40001);
    }
    // 多行的说明是正常的
    assertThat(updateKb(admin, id, Map.of("description", "第一行\n第二行")).getResponse().getStatus())
        .isEqualTo(200);
  }

  private MvcResult createKbVia(String token, Map<String, Object> body) throws Exception {
    return send(post("/api/v1/kbs"), token, body);
  }

  private MvcResult deleteKb(String token, long id) throws Exception {
    return send(delete("/api/v1/kbs/" + id), token, null);
  }

  private MvcResult members(String token, long kbId, String query) throws Exception {
    return getWith("/api/v1/kbs/" + kbId + "/members" + query, token);
  }

  private MvcResult setMember(String token, long kbId, Object userId, String role)
      throws Exception {
    Map<String, Object> body = new HashMap<>();
    body.put("userId", userId);
    body.put("role", role);
    return send(post("/api/v1/kbs/" + kbId + "/members"), token, body);
  }

  private MvcResult removeMember(String token, long kbId, long userId) throws Exception {
    return send(delete("/api/v1/kbs/" + kbId + "/members/" + userId), token, null);
  }

  private void assertError400(MvcResult result) throws Exception {
    assertThat(result.getResponse().getStatus()).as(body(result)).isEqualTo(400);
    assertThat(read(result, "$.code")).isEqualTo("40001");
  }

  // ------------------------------------------------------------------ 列表

  @Test
  void anAdminSeesEveryKnowledgeBaseAsManager() throws Exception {
    createKb("Other");
    MvcResult result = listKbs(admin, "");

    assertThat(read(result, "$.data.total")).isEqualTo("2");
    assertThat(JsonPath.<List<String>>read(body(result), "$.data.items[*].role"))
        .containsExactly("MANAGER", "MANAGER");
  }

  @Test
  void aMemberSeesOnlyTheirOwnKnowledgeBasesWithTheirRole() throws Exception {
    long other = createKb("Other");
    addMember(other, mgrId, "VIEWER");
    createKb("Hidden");

    MvcResult result = listKbs(mgr, "");

    assertThat(read(result, "$.data.total")).isEqualTo("2");
    assertThat(read(result, "$.data.items[0].name")).isEqualTo("Main");
    assertThat(read(result, "$.data.items[0].role")).isEqualTo("MANAGER");
    assertThat(read(result, "$.data.items[1].name")).isEqualTo("Other");
    assertThat(read(result, "$.data.items[1].role")).isEqualTo("VIEWER");
    assertThat(kbNames(viewer)).containsExactly("Main");
    assertThat(read(listKbs(viewer, ""), "$.data.items[0].role")).isEqualTo("VIEWER");
  }

  @Test
  void aUserWithoutMembershipsGetsAnEmptyPage() throws Exception {
    MvcResult result = listKbs(outsider, "?page=2&size=5");

    assertThat(JsonPath.<List<?>>read(body(result), "$.data.items")).isEmpty();
    assertThat(read(result, "$.data.total")).isEqualTo("0");
    assertThat(read(result, "$.data.page")).isEqualTo("2");
    assertThat(read(result, "$.data.size")).isEqualTo("5");
  }

  @Test
  void deletedKnowledgeBasesAreNotListedEvenForTheirMembers() throws Exception {
    long gone = createKb("Gone");
    addMember(gone, mgrId, "MANAGER");
    jdbc.update("UPDATE knowledge_base SET deleted = true WHERE id = ?", gone);

    assertThat(kbNames(mgr)).containsExactly("Main");
    assertThat(kbNames(admin)).containsExactly("Main");
  }

  @Test
  void anAdminWhoIsAlsoAViewerMemberIsStillManagerEverywhere() throws Exception {
    addMember(kb, rootId, "VIEWER");
    assertThat(read(listKbs(admin, ""), "$.data.items[0].role")).isEqualTo("MANAGER");
    assertThat(updateKb(admin, kb, Map.of("name", "Renamed")).getResponse().getStatus())
        .isEqualTo(200);
  }

  @Test
  void listIsPagedInIdOrderAndRejectsBadPaging() throws Exception {
    for (int i = 1; i <= 24; i++) {
      createKb(String.format("kb%02d", i));
    }
    MvcResult page = listKbs(admin, "?page=3&size=10");
    assertThat(read(page, "$.data.total")).isEqualTo("25");
    assertThat(JsonPath.<List<?>>read(body(page), "$.data.items")).hasSize(5);
    assertThat(read(page, "$.data.items[4].name")).isEqualTo("kb24");
    assertThat(read(page, "$.data.page")).isEqualTo("3");
    assertThat(read(page, "$.data.size")).isEqualTo("10");

    for (String query : List.of("?page=0", "?size=0", "?size=101", "?page=abc")) {
      assertError400(listKbs(admin, query));
    }
  }

  @Test
  void listItemsHaveExactlyTheDocumentedFieldsWithStringIds() throws Exception {
    MvcResult result = listKbs(admin, "");
    Map<String, Object> item = JsonPath.read(body(result), "$.data.items[0]");
    assertThat(item.keySet())
        .containsExactlyInAnyOrder(
            "id", "name", "description", "customerName", "role", "createdBy", "createdAt");
    assertThat(item.get("id")).isEqualTo(Long.toString(kb));
    assertThat(item.get("createdBy")).isEqualTo(Long.toString(rootId));
  }

  @Test
  void listNeedsALogin() throws Exception {
    assertError(listKbs(null, ""), 401, 40101);
  }

  // ------------------------------------------------------------------ 创建

  @Test
  void anAdminCreatesAKnowledgeBase() throws Exception {
    MvcResult result =
        createKbVia(
            admin,
            Map.of("name", "  Customer A  ", "description", "Deploy docs", "customerName", "ACME"));

    assertThat(result.getResponse().getStatus()).isEqualTo(200);
    assertThat(read(result, "$.data.name")).isEqualTo("Customer A");
    assertThat(read(result, "$.data.description")).isEqualTo("Deploy docs");
    assertThat(read(result, "$.data.customerName")).isEqualTo("ACME");
    assertThat(read(result, "$.data.role")).isEqualTo("MANAGER");
    assertThat(read(result, "$.data.createdBy")).isEqualTo(Long.toString(rootId));
    assertThat(read(result, "$.data.createdAt")).isNotEqualTo("null");
    assertThat(kbNames(admin)).contains("Customer A");
  }

  @Test
  void optionalFieldsAreTrimmedOnCreateAndUpdate() throws Exception {
    MvcResult created =
        createKbVia(
            admin, Map.of("name", "Trim", "description", "  desc  ", "customerName", "  ACME  "));
    assertThat(read(created, "$.data.description")).isEqualTo("desc");
    assertThat(read(created, "$.data.customerName")).isEqualTo("ACME");

    MvcResult updated =
        updateKb(
            admin,
            Long.parseLong(read(created, "$.data.id")),
            Map.of("description", " d2 ", "customerName", " C2 "));
    assertThat(read(updated, "$.data.description")).isEqualTo("d2");
    assertThat(read(updated, "$.data.customerName")).isEqualTo("C2");
  }

  @Test
  void blankOptionalFieldsAreStoredAsNullAndNamesMayRepeat() throws Exception {
    MvcResult first =
        createKbVia(admin, Map.of("name", "Same", "description", "  ", "customerName", ""));
    assertThat(read(first, "$.data.description")).isEqualTo("null");
    assertThat(read(first, "$.data.customerName")).isEqualTo("null");
    assertThat(createKbVia(admin, Map.of("name", "Same")).getResponse().getStatus()).isEqualTo(200);
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM knowledge_base WHERE name = 'Same'", Integer.class))
        .isEqualTo(2);
  }

  @Test
  void createRejectsBadInput() throws Exception {
    assertError400(createKbVia(admin, Map.of()));
    assertError400(createKbVia(admin, Map.of("name", "   ")));
    assertError400(createKbVia(admin, Map.of("name", "n".repeat(101))));
    assertError400(createKbVia(admin, Map.of("name", "ok", "description", "d".repeat(2001))));
    assertError400(createKbVia(admin, Map.of("name", "ok", "customerName", "c".repeat(101))));
    assertThat(
            createKbVia(admin, Map.of("name", "n".repeat(100), "description", "d".repeat(2000)))
                .getResponse()
                .getStatus())
        .isEqualTo(200);
  }

  @Test
  void onlyAnAdminCanCreateEvenARespectedManagerWithAnInvalidBody() throws Exception {
    assertError(createKbVia(mgr, Map.of("name", "x")), 403, 40300);
    assertError(createKbVia(mgr, Map.of()), 403, 40300);
    assertError(createKbVia(null, Map.of("name", "x")), 401, 40101);
    assertThat(jdbc.queryForObject("SELECT count(*) FROM knowledge_base", Integer.class))
        .isEqualTo(1);
  }

  // ------------------------------------------------------------------ 修改

  @Test
  void aManagerUpdatesOnlyTheFieldsSent() throws Exception {
    jdbc.update(
        "UPDATE knowledge_base SET description = 'old', customer_name = 'ACME' WHERE id = ?", kb);

    MvcResult result = updateKb(mgr, kb, Map.of("name", "  Renamed "));

    assertThat(result.getResponse().getStatus()).isEqualTo(200);
    assertThat(read(result, "$.data.name")).isEqualTo("Renamed");
    assertThat(read(result, "$.data.description")).isEqualTo("old");
    assertThat(read(result, "$.data.customerName")).isEqualTo("ACME");
    assertThat(read(result, "$.data.role")).isEqualTo("MANAGER");
  }

  @Test
  void updateCanClearDescriptionAndCustomerName() throws Exception {
    jdbc.update(
        "UPDATE knowledge_base SET description = 'old', customer_name = 'ACME' WHERE id = ?", kb);
    MvcResult result = updateKb(mgr, kb, Map.of("description", "", "customerName", ""));
    assertThat(read(result, "$.data.description")).isEqualTo("null");
    assertThat(read(result, "$.data.customerName")).isEqualTo("null");
  }

  @Test
  void anEmptyUpdateChangesNothing() throws Exception {
    MvcResult result = updateKb(mgr, kb, Map.of());
    assertThat(result.getResponse().getStatus()).isEqualTo(200);
    assertThat(read(result, "$.data.name")).isEqualTo("Main");
  }

  @Test
  void updateRejectsBadInput() throws Exception {
    assertError400(updateKb(mgr, kb, Map.of("name", "   ")));
    assertError400(updateKb(mgr, kb, Map.of("name", "n".repeat(101))));
    assertError400(updateKb(mgr, kb, Map.of("description", "d".repeat(2001))));
    assertError400(send(put("/api/v1/kbs/abc"), mgr, Map.of("name", "x")));
    assertThat(
            jdbc.queryForObject("SELECT name FROM knowledge_base WHERE id = ?", String.class, kb))
        .isEqualTo("Main");
  }

  @Test
  void aViewerAndAnOutsiderCannotUpdate() throws Exception {
    assertError(updateKb(viewer, kb, Map.of("name", "x")), 403, 40301);
    assertError(updateKb(outsider, kb, Map.of("name", "x")), 403, 40301);
    assertThat(
            jdbc.queryForObject("SELECT name FROM knowledge_base WHERE id = ?", String.class, kb))
        .isEqualTo("Main");
  }

  @Test
  void aMemberCannotTellAnUnknownKnowledgeBaseFromOneTheyMayNotUse() throws Exception {
    MvcResult unknown = updateKb(outsider, 987_654_321L, Map.of("name", "x"));
    MvcResult forbidden = updateKb(outsider, kb, Map.of("name", "x"));

    assertError(unknown, 403, 40301);
    assertError(forbidden, 403, 40301);
    assertThat(read(unknown, "$.message")).isEqualTo(read(forbidden, "$.message"));
    // 成员接口也一样
    assertError(members(outsider, 987_654_321L, ""), 403, 40301);
    assertError(setMember(outsider, 987_654_321L, mgrId, "VIEWER"), 403, 40301);
  }

  @Test
  void anAdminGetsKnowledgeBaseNotFoundForUnknownAndDeletedOnes() throws Exception {
    assertError(updateKb(admin, 987_654_321L, Map.of("name", "x")), 404, 40402);
    assertError(members(admin, 987_654_321L, ""), 404, 40402);
    assertError(setMember(admin, 987_654_321L, mgrId, "VIEWER"), 404, 40402);
    assertError(removeMember(admin, 987_654_321L, mgrId), 404, 40402);

    jdbc.update("UPDATE knowledge_base SET deleted = true WHERE id = ?", kb);
    MvcResult result = updateKb(admin, kb, Map.of("name", "x"));
    assertError(result, 404, 40402);
    assertThat(read(result, "$.message")).isEqualTo("知识库不存在");
    // 同一个已删除的库，成员只会得到 40301
    assertError(updateKb(mgr, kb, Map.of("name", "x")), 403, 40301);
  }

  @Test
  void aManagerOfOneKnowledgeBaseCannotManageAnother() throws Exception {
    long other = createKb("Other");
    addMember(other, viewerId, "MANAGER");
    assertError(updateKb(mgr, other, Map.of("name", "x")), 403, 40301);
    assertError(members(mgr, other, ""), 403, 40301);
  }

  // ------------------------------------------------------------------ 删除

  @Test
  void deleteSoftDeletesAndQueuesACleanupTask() throws Exception {
    assertThat(kbNames(mgr)).containsExactly("Main"); // 先让缓存有内容
    assertThat(kbNames(viewer)).containsExactly("Main");

    assertThat(deleteKb(admin, kb).getResponse().getStatus()).isEqualTo(200);

    assertThat(
            jdbc.queryForObject(
                "SELECT deleted FROM knowledge_base WHERE id = ?", Boolean.class, kb))
        .isTrue();
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM kb_member WHERE kb_id = ?", Integer.class, kb))
        .isEqualTo(2);
    Map<String, Object> task = jdbc.queryForMap("SELECT * FROM ingest_task");
    assertThat(task.get("action")).isEqualTo("delete_kb");
    assertThat(task.get("status")).isEqualTo("PENDING");
    assertThat(task.get("kb_id")).isEqualTo(kb);
    assertThat(task.get("doc_id")).isNull();
    assertThat(task.get("published_at")).isNotNull(); // 提交之后立刻投递（ADR 0012）
    assertThat(task.get("attempts")).isEqualTo(0);
    // 缓存在提交之后失效：成员立刻看不到了
    assertThat(kbNames(mgr)).isEmpty();
    assertThat(kbNames(viewer)).isEmpty();
    assertThat(kbNames(admin)).isEmpty();
  }

  @Test
  void deletingTwiceOrDeletingAnUnknownOneIsNotFound() throws Exception {
    deleteKb(admin, kb);
    assertError(deleteKb(admin, kb), 404, 40402);
    assertError(deleteKb(admin, 987_654_321L), 404, 40402);
    assertThat(jdbc.queryForObject("SELECT count(*) FROM ingest_task", Integer.class)).isEqualTo(1);
  }

  @Test
  void aFailedDeleteLeavesNoTaskBehind() throws Exception {
    assertError(deleteKb(admin, 987_654_321L), 404, 40402);
    assertThat(jdbc.queryForObject("SELECT count(*) FROM ingest_task", Integer.class)).isZero();
  }

  @Test
  void onlyAnAdminCanDeleteEvenTheManager() throws Exception {
    assertError(deleteKb(mgr, kb), 403, 40300);
    assertError(deleteKb(viewer, kb), 403, 40300);
    assertError(deleteKb(null, kb), 401, 40101);
    assertThat(
            jdbc.queryForObject(
                "SELECT deleted FROM knowledge_base WHERE id = ?", Boolean.class, kb))
        .isFalse();
  }

  @Test
  void afterDeletionTheManagerLosesEveryOperationOnTheKnowledgeBase() throws Exception {
    kbNames(mgr);
    deleteKb(admin, kb);
    assertError(updateKb(mgr, kb, Map.of("name", "x")), 403, 40301);
    assertError(members(mgr, kb, ""), 403, 40301);
  }

  @Test
  void deletingTheSameKnowledgeBaseConcurrentlyQueuesExactlyOneTask() throws Exception {
    int attempts = 5;
    ExecutorService pool = Executors.newFixedThreadPool(attempts);
    CountDownLatch start = new CountDownLatch(1);
    List<Future<Integer>> results = new ArrayList<>();
    for (int i = 0; i < attempts; i++) {
      results.add(
          pool.submit(() -> {
            start.await();
            return deleteKb(admin, kb).getResponse().getStatus();
          }));
    }
    start.countDown();
    List<Integer> statuses = new ArrayList<>();
    for (Future<Integer> f : results) {
      statuses.add(f.get(30, TimeUnit.SECONDS));
    }
    pool.shutdown();

    assertThat(statuses).filteredOn(s -> s == 200).hasSize(1);
    assertThat(statuses).filteredOn(s -> s == 404).hasSize(attempts - 1);
    assertThat(jdbc.queryForObject("SELECT count(*) FROM ingest_task", Integer.class)).isEqualTo(1);
  }

  // ------------------------------------------------------------------ 成员

  @Test
  void aManagerListsMembersSortedByUsernameWithTheirDetails() throws Exception {
    jdbc.update("UPDATE sys_user SET enabled = false WHERE id = ?", viewerId);

    MvcResult result = members(mgr, kb, "");

    assertThat(read(result, "$.data.total")).isEqualTo("2");
    assertThat(read(result, "$.data.items[0].username")).isEqualTo("mgr");
    assertThat(read(result, "$.data.items[0].role")).isEqualTo("MANAGER");
    assertThat(read(result, "$.data.items[0].userId")).isEqualTo(Long.toString(mgrId));
    assertThat(read(result, "$.data.items[0].displayName")).isEqualTo("MGR");
    assertThat(read(result, "$.data.items[0].enabled")).isEqualTo("true");
    assertThat(read(result, "$.data.items[0].createdAt")).isNotEqualTo("null");
    assertThat(read(result, "$.data.items[1].username")).isEqualTo("viewer");
    assertThat(read(result, "$.data.items[1].enabled")).isEqualTo("false");
    Map<String, Object> item = JsonPath.read(body(result), "$.data.items[0]");
    assertThat(item.keySet())
        .containsExactlyInAnyOrder(
            "userId", "username", "displayName", "role", "enabled", "createdAt");
    assertThat(members(admin, kb, "").getResponse().getStatus()).isEqualTo(200);
  }

  @Test
  void membersAreSortedByUsernameNotByWhenTheyJoined() throws Exception {
    addMember(kb, createUser("aaa-late", PASSWORD, "MEMBER", true), "VIEWER");
    MvcResult result = members(mgr, kb, "");
    assertThat(JsonPath.<List<String>>read(body(result), "$.data.items[*].username"))
        .containsExactly("aaa-late", "mgr", "viewer");
  }

  @Test
  void memberListIsPaged() throws Exception {
    for (int i = 1; i <= 5; i++) {
      addMember(kb, createUser("extra" + i, PASSWORD, "MEMBER", true), "VIEWER");
    }
    MvcResult page = members(mgr, kb, "?page=2&size=3");
    assertThat(read(page, "$.data.total")).isEqualTo("7");
    assertThat(JsonPath.<List<?>>read(body(page), "$.data.items")).hasSize(3);
    assertThat(read(page, "$.data.page")).isEqualTo("2");
    assertThat(read(page, "$.data.size")).isEqualTo("3");
    assertError400(members(mgr, kb, "?size=101"));
  }

  @Test
  void aViewerAndAnOutsiderCannotSeeOrChangeMembers() throws Exception {
    for (String token : List.of(viewer, outsider)) {
      assertError(members(token, kb, ""), 403, 40301);
      assertError(setMember(token, kb, outsiderId, "VIEWER"), 403, 40301);
      assertError(removeMember(token, kb, viewerId), 403, 40301);
    }
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM kb_member WHERE kb_id = ?", Integer.class, kb))
        .isEqualTo(2);
  }

  @Test
  void addingAMemberGivesThemAccessImmediately() throws Exception {
    assertThat(kbNames(outsider)).isEmpty(); // 空结果也被缓存了

    MvcResult result = setMember(mgr, kb, outsiderId, "VIEWER");

    assertThat(result.getResponse().getStatus()).isEqualTo(200);
    assertThat(read(result, "$.data.username")).isEqualTo("outsider");
    assertThat(read(result, "$.data.role")).isEqualTo("VIEWER");
    assertThat(kbNames(outsider)).containsExactly("Main");
    assertThat(read(listKbs(outsider, ""), "$.data.items[0].role")).isEqualTo("VIEWER");
  }

  @Test
  void settingTheRoleOfAnExistingMemberUpdatesItAtOnce() throws Exception {
    assertError(updateKb(viewer, kb, Map.of("name", "x")), 403, 40301);

    MvcResult result = setMember(mgr, kb, viewerId, "MANAGER");

    assertThat(read(result, "$.data.role")).isEqualTo("MANAGER");
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM kb_member WHERE kb_id = ?", Integer.class, kb))
        .isEqualTo(2);
    assertThat(updateKb(viewer, kb, Map.of("name", "By viewer")).getResponse().getStatus())
        .isEqualTo(200);

    setMember(admin, kb, viewerId, "VIEWER");
    assertError(updateKb(viewer, kb, Map.of("name", "again")), 403, 40301);
  }

  @Test
  void settingTheSameRoleTwiceIsHarmless() throws Exception {
    assertThat(setMember(mgr, kb, viewerId, "VIEWER").getResponse().getStatus()).isEqualTo(200);
    assertThat(setMember(mgr, kb, viewerId, "VIEWER").getResponse().getStatus()).isEqualTo(200);
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM kb_member WHERE kb_id = ?", Integer.class, kb))
        .isEqualTo(2);
  }

  @Test
  void addingTheSameMemberConcurrentlyLeavesOneRow() throws Exception {
    int attempts = 6;
    ExecutorService pool = Executors.newFixedThreadPool(attempts);
    CountDownLatch start = new CountDownLatch(1);
    List<Future<Integer>> results = new ArrayList<>();
    for (int i = 0; i < attempts; i++) {
      results.add(
          pool.submit(() -> {
            start.await();
            return setMember(mgr, kb, outsiderId, "VIEWER").getResponse().getStatus();
          }));
    }
    start.countDown();
    for (Future<Integer> f : results) {
      assertThat(f.get(30, TimeUnit.SECONDS)).isEqualTo(200);
    }
    pool.shutdown();
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM kb_member WHERE user_id = ?", Integer.class, outsiderId))
        .isEqualTo(1);
  }

  @Test
  void theUserIdMayBeSentAsAStringBecauseIdsAreStringsInJson() throws Exception {
    assertThat(setMember(mgr, kb, Long.toString(outsiderId), "VIEWER").getResponse().getStatus())
        .isEqualTo(200);
  }

  @Test
  void setMemberRejectsBadInput() throws Exception {
    assertError(setMember(mgr, kb, 987_654_321L, "VIEWER"), 404, 40400);
    assertThat(read(setMember(mgr, kb, 987_654_321L, "VIEWER"), "$.message")).isEqualTo("用户不存在");
    assertError400(setMember(mgr, kb, outsiderId, "viewer"));
    assertError400(setMember(mgr, kb, outsiderId, "ADMIN"));
    assertError400(setMember(mgr, kb, outsiderId, null));
    assertError400(setMember(mgr, kb, null, "VIEWER"));
    assertError400(setMember(mgr, kb, 0, "VIEWER"));
    assertError400(setMember(mgr, kb, -5, "VIEWER"));
    assertError400(setMember(mgr, kb, "abc", "VIEWER"));
    assertError400(send(post("/api/v1/kbs/" + kb + "/members"), mgr, "{bad json"));
  }

  @Test
  void aDisabledUserAndAnAdminCanBeAddedAsMembers() throws Exception {
    long dormant = createUser("dormant", PASSWORD, "MEMBER", false);
    assertThat(setMember(mgr, kb, dormant, "VIEWER").getResponse().getStatus()).isEqualTo(200);
    assertThat(setMember(mgr, kb, rootId, "VIEWER").getResponse().getStatus()).isEqualTo(200);
  }

  @Test
  void removingAMemberTakesAccessAwayImmediately() throws Exception {
    assertThat(kbNames(viewer)).containsExactly("Main");

    assertThat(removeMember(mgr, kb, viewerId).getResponse().getStatus()).isEqualTo(200);

    assertThat(kbNames(viewer)).isEmpty();
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM kb_member WHERE user_id = ?", Integer.class, viewerId))
        .isZero();
  }

  @Test
  void removingSomeoneWhoIsNotAMemberIs404AndNothingElseChanges() throws Exception {
    MvcResult result = removeMember(mgr, kb, outsiderId);
    assertError(result, 404, 40400);
    assertThat(read(result, "$.message")).isEqualTo("该用户不是此知识库的成员");
    assertError(removeMember(mgr, kb, 987_654_321L), 404, 40400);
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM kb_member WHERE kb_id = ?", Integer.class, kb))
        .isEqualTo(2);
  }

  @Test
  void aManagerMayRemoveThemselvesAndLosesAccessAtOnce() throws Exception {
    assertThat(removeMember(mgr, kb, mgrId).getResponse().getStatus()).isEqualTo(200);
    assertError(members(mgr, kb, ""), 403, 40301);
    assertThat(kbNames(mgr)).isEmpty();
    // 没有 MANAGER 的库，ADMIN 仍然能管理
    assertThat(members(admin, kb, "").getResponse().getStatus()).isEqualTo(200);
  }

  @Test
  void aDemotedAdminOnlySeesTheirMemberships() throws Exception {
    addMember(kb, rootId, "VIEWER");
    createKb("Second");
    assertThat(kbNames(admin)).containsExactly("Main", "Second");

    jdbc.update("UPDATE sys_user SET system_role = 'MEMBER' WHERE id = ?", rootId);

    assertThat(kbNames(admin)).containsExactly("Main");
    assertThat(read(listKbs(admin, ""), "$.data.items[0].role")).isEqualTo("VIEWER");
  }

  // ------------------------------------------------------------------ 权限缓存

  private AuthUser authUser(long id, String role) {
    return new AuthUser(id, "u" + id, "U", null, role);
  }

  @Test
  void thePermissionLookupIsCachedPerUserAndVersion() throws Exception {
    kbNames(viewer);

    String key = "kbacc:" + viewerId + ":0";
    assertThat(redis.opsForValue().get(key)).isEqualTo(kb + "=VIEWER");

    // 绕过接口直接改库：缓存没有失效，所以看不到
    long other = createKb("Other");
    addMember(other, viewerId, "VIEWER");
    assertThat(kbNames(viewer)).containsExactly("Main");

    access.invalidate(viewerId);
    assertThat(kbNames(viewer)).containsExactly("Main", "Other");
    assertThat(redis.opsForValue().get("kbacc-ver:" + viewerId)).isEqualTo("1");
    assertThat(redis.hasKey("kbacc:" + viewerId + ":1")).isTrue();
  }

  @Test
  void anEmptyPermissionSetIsCachedToo() throws Exception {
    kbNames(outsider);
    assertThat(redis.opsForValue().get("kbacc:" + outsiderId + ":0")).isEmpty();
    addMember(kb, outsiderId, "VIEWER"); // 绕过接口
    assertThat(kbNames(outsider)).isEmpty(); // 空集合命中了缓存，不是"没有缓存"
  }

  @Test
  void anAdminsAccessIsNeverCached() throws Exception {
    kbNames(admin);
    createKb("Fresh");
    assertThat(kbNames(admin)).containsExactly("Main", "Fresh");
    assertThat(redis.keys("kbacc*:" + rootId + "*")).isEmpty();
    assertThat(redis.keys("kbacc-ver:" + rootId)).isEmpty();
  }

  @Test
  void anAdminIsManagerOfEveryKnowledgeBaseThatIsNotDeleted() throws Exception {
    long gone = createKb("Gone");
    jdbc.update("UPDATE knowledge_base SET deleted = true WHERE id = ?", gone);
    long second = createKb("Second");

    Map<Long, KbRole> roles = access.accessible(authUser(rootId, "ADMIN"));

    assertThat(roles).containsOnlyKeys(kb, second);
    assertThat(roles.values()).containsOnly(KbRole.MANAGER);
  }

  @Test
  void requireMemberAcceptsViewersManagersAndAdminsAndRefusesEveryoneElse() throws Exception {
    AuthUser viewerUser = authUser(viewerId, "MEMBER");

    assertThat(access.requireMember(viewerUser, kb)).isEqualTo(KbRole.VIEWER);
    assertThat(access.requireMember(authUser(mgrId, "MEMBER"), kb)).isEqualTo(KbRole.MANAGER);
    assertThat(access.requireMember(authUser(rootId, "ADMIN"), kb)).isEqualTo(KbRole.MANAGER);
    assertThatThrownBy(() -> access.requireMember(authUser(outsiderId, "MEMBER"), kb))
        .isInstanceOfSatisfying(
            BusinessException.class,
            e -> assertThat(e.errorCode()).isEqualTo(ErrorCode.KB_ACCESS_DENIED));
    assertThatThrownBy(() -> access.requireManager(viewerUser, kb))
        .isInstanceOfSatisfying(
            BusinessException.class,
            e -> assertThat(e.errorCode()).isEqualTo(ErrorCode.KB_ACCESS_DENIED));
    assertThat(access.requireManager(authUser(mgrId, "MEMBER"), kb)).isEqualTo(KbRole.MANAGER);
  }

  @Test
  void aStaleWriterCannotOverwriteTheNewPermissions() throws Exception {
    // 读请求在变更提交之前拿到了版本号 0，读到旧数据；之后变更提交、版本加一；读请求这时才把旧数据写进缓存
    long versionBeforeChange = cache.version(outsiderId);
    Map<Long, KbRole> staleData = new LinkedHashMap<>();
    addMember(kb, outsiderId, "VIEWER"); // 变更提交
    access.invalidate(outsiderId);
    cache.put(outsiderId, versionBeforeChange, staleData); // 迟到的写入

    assertThat(access.accessible(authUser(outsiderId, "MEMBER"))).containsEntry(kb, KbRole.VIEWER);
    assertThat(kbNames(outsider)).containsExactly("Main");
  }

  @Test
  void aSlowReaderThatStraddlesAChangeDoesNotPoisonTheCache() throws Exception {
    // 读请求读完旧数据之后、写缓存之前，变更提交并让缓存失效。它写回的必须是旧版本的键
    KbMemberMapper realMapper = members;
    KbMemberMapper straddling = mock(KbMemberMapper.class, delegatesTo(realMapper));
    long other = createKb("Other");
    doAnswer(
            invocation -> {
              Object oldData = realMapper.findRolesByUser(outsiderId);
              addMember(other, outsiderId, "VIEWER"); // 变更提交
              cache.invalidate(outsiderId); // 并让缓存失效
              return oldData;
            })
        .when(straddling)
        .findRolesByUser(outsiderId);
    KbAccessService slowReader = new KbAccessService(knowledgeBases, straddling, cache);

    assertThat(slowReader.accessible(authUser(outsiderId, "MEMBER"))).isEmpty(); // 它读到的是旧数据

    // 别的请求必须看到新数据，而不是被那份旧数据"毒化"的缓存
    assertThat(access.accessible(authUser(outsiderId, "MEMBER"))).containsKey(other);
  }

  @Test
  void deletingAKnowledgeBaseBumpsTheVersionOfEveryMember() throws Exception {
    deleteKb(admin, kb);
    assertThat(redis.opsForValue().get("kbacc-ver:" + mgrId)).isEqualTo("1");
    assertThat(redis.opsForValue().get("kbacc-ver:" + viewerId)).isEqualTo("1");
    assertThat(redis.hasKey("kbacc-ver:" + outsiderId)).isFalse();
  }

  @Test
  void aFailedDeleteDoesNotBumpAnyVersion() throws Exception {
    deleteKb(admin, 987_654_321L);
    assertThat(redis.keys("kbacc-ver:*")).isEmpty();
  }

  @Test
  void aCorruptCacheEntryIsTreatedAsAMiss() throws Exception {
    redis.opsForValue().set("kbacc:" + viewerId + ":0", "garbage,,=,x=VIEWER");
    assertThat(kbNames(viewer)).containsExactly("Main");
    assertThat(redis.opsForValue().get("kbacc:" + viewerId + ":0")).isEqualTo(kb + "=VIEWER");
  }

  @Test
  void entriesExpireAfterTenMinutesAndTheVersionKeyOutlivesThem() throws Exception {
    kbNames(viewer);
    access.invalidate(viewerId);
    assertThat(redis.getExpire("kbacc-ver:" + viewerId, TimeUnit.DAYS)).isBetween(29L, 30L);
    kbNames(viewer);
    assertThat(redis.getExpire("kbacc:" + viewerId + ":1", TimeUnit.SECONDS))
        .isBetween(9L * 60, 10L * 60);
  }
}
