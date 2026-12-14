package com.implmind.server.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.implmind.server.ApiTestSupport;
import com.jayway.jsonpath.JsonPath;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MvcResult;

/** 会话的新建、列表、消息历史、删除（ADR 0013）。 */
class ConversationIntegrationTest extends ApiTestSupport {

  private long rootId;
  private long aliceId;
  private long bobId;
  private long kbA; // alice VIEWER，bob VIEWER
  private long kbB; // alice MANAGER
  private long kbC; // 没有任何成员
  private String admin;
  private String alice;
  private String bob;
  private String carol;

  @BeforeEach
  void setUp() throws Exception {
    rootId = createUser("root", PASSWORD, "ADMIN", true);
    aliceId = createUser("alice", PASSWORD, "MEMBER", true);
    bobId = createUser("bob", PASSWORD, "MEMBER", true);
    createUser("carol", PASSWORD, "MEMBER", true);
    kbA = createKb("A");
    kbB = createKb("B");
    kbC = createKb("C");
    addMember(kbA, aliceId, "VIEWER");
    addMember(kbA, bobId, "VIEWER");
    addMember(kbB, aliceId, "MANAGER");
    admin = accessTokenOf("root", PASSWORD);
    alice = accessTokenOf("alice", PASSWORD);
    bob = accessTokenOf("bob", PASSWORD);
    carol = accessTokenOf("carol", PASSWORD);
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

  private MvcResult create(String token, Object body) throws Exception {
    return send(post("/api/v1/conversations"), token, body);
  }

  private long createFor(String token, long... kbIds) throws Exception {
    List<String> ids = new ArrayList<>();
    for (long id : kbIds) {
      ids.add(Long.toString(id));
    }
    MvcResult result = create(token, Map.of("kbIds", ids));
    assertThat(result.getResponse().getStatus()).as(body(result)).isEqualTo(200);
    return Long.parseLong(read(result, "$.data.id"));
  }

  private long addMessage(long conversationId, String role, String content, String status) {
    return jdbc.queryForObject(
        "INSERT INTO message (conversation_id, role, content, status) VALUES (?, ?, ?, ?) "
            + "RETURNING id",
        Long.class,
        conversationId,
        role,
        content,
        status);
  }

  /** 让会话"有新的活动"：任何 UPDATE 都会触发 updated_at = now()。 */
  private void touch(long conversationId) {
    jdbc.update("UPDATE conversation SET title = title WHERE id = ?", conversationId);
  }

  private List<String> listedIds(String token, String query) throws Exception {
    MvcResult result = getWith("/api/v1/conversations" + query, token);
    assertThat(result.getResponse().getStatus()).as(body(result)).isEqualTo(200);
    return JsonPath.read(body(result), "$.data.items[*].id");
  }

  private List<String> strings(MvcResult result, String path) throws Exception {
    List<Object> raw = JsonPath.read(body(result), path);
    return raw.stream().map(String::valueOf).toList();
  }

  private int count(String sql, Object... args) {
    return jdbc.queryForObject(sql, Integer.class, args);
  }

  // ------------------------------------------------------------------ 新建

  @Test
  void aViewerCanCreateAConversationOverTheirKnowledgeBase() throws Exception {
    MvcResult result = create(alice, Map.of("kbIds", List.of(Long.toString(kbA))));

    assertThat(result.getResponse().getStatus()).isEqualTo(200);
    assertThat(read(result, "$.data.id")).matches("[0-9]+");
    assertThat(read(result, "$.data.title")).isEqualTo("null");
    assertThat(strings(result, "$.data.kbIds")).containsExactly(Long.toString(kbA));
    assertThat(read(result, "$.data.createdAt")).isNotBlank();
    assertThat(
            jdbc.queryForObject(
                "SELECT user_id FROM conversation WHERE id = ?",
                Long.class,
                Long.parseLong(read(result, "$.data.id"))))
        .isEqualTo(aliceId);
  }

  @Test
  void idsMayBeNumbersOrStringsAndAreDeduplicatedKeepingTheFirstOrder() throws Exception {
    String body = "{\"kbIds\": [" + kbB + ", \"" + kbA + "\", " + kbB + ", \"" + kbA + "\"]}";
    MvcResult result = create(alice, body);

    assertThat(result.getResponse().getStatus()).as(body(result)).isEqualTo(200);
    assertThat(strings(result, "$.data.kbIds"))
        .containsExactly(Long.toString(kbB), Long.toString(kbA));
    assertThat(
            jdbc.queryForObject(
                "SELECT kb_ids::text FROM conversation WHERE id = ?",
                String.class,
                Long.parseLong(read(result, "$.data.id"))))
        .isEqualTo("{" + kbB + "," + kbA + "}");
  }

  @Test
  void aKnowledgeBaseTheUserIsNotAMemberOfIsRefusedAndNothingIsCreated() throws Exception {
    assertError(create(alice, Map.of("kbIds", List.of(kbA, kbC))), 403, 40301);
    assertError(create(carol, Map.of("kbIds", List.of(kbA))), 403, 40301);

    assertThat(count("SELECT count(*) FROM conversation")).isZero();
  }

  @Test
  void aNonexistentKnowledgeBaseIs40301ForMembersAnd40402ForAdmins() throws Exception {
    assertError(create(alice, Map.of("kbIds", List.of(kbA, 999999))), 403, 40301);
    assertError(create(admin, Map.of("kbIds", List.of(999999))), 404, 40402);
  }

  @Test
  void aDeletedKnowledgeBaseIsTreatedLikeAMissingOne() throws Exception {
    MvcResult deleted = send(delete("/api/v1/kbs/" + kbA), admin, null);
    assertThat(deleted.getResponse().getStatus()).isEqualTo(200);

    assertError(create(alice, Map.of("kbIds", List.of(kbA))), 403, 40301);
    assertError(create(admin, Map.of("kbIds", List.of(kbA))), 404, 40402);
  }

  @Test
  void anAdminCanCreateOverAnyKnowledgeBase() throws Exception {
    long id = createFor(admin, kbA, kbB, kbC);
    assertThat(count("SELECT cardinality(kb_ids) FROM conversation WHERE id = ?", id)).isEqualTo(3);
  }

  @Test
  void kbIdsMustBePresentNonEmptyPositiveAndAtMost50() throws Exception {
    assertError(create(alice, "{}"), 400, 40001);
    assertError(create(alice, "{\"kbIds\": null}"), 400, 40001);
    assertError(create(alice, "{\"kbIds\": []}"), 400, 40001);
    assertError(create(alice, "{\"kbIds\": [null]}"), 400, 40001);
    assertError(create(alice, "{\"kbIds\": [0]}"), 400, 40001);
    assertError(create(alice, "{\"kbIds\": [-1]}"), 400, 40001);
    assertError(create(alice, "{\"kbIds\": [\"abc\"]}"), 400, 40001);
    assertError(create(alice, "{\"kbIds\": \"" + kbA + "\"}"), 400, 40001);

    List<Long> fifty =
        jdbc.queryForList(
            "INSERT INTO knowledge_base (name, created_by) "
                + "SELECT 'bulk' || g, ? FROM generate_series(1, 50) g RETURNING id",
            Long.class,
            rootId);
    assertThat(create(admin, Map.of("kbIds", fifty)).getResponse().getStatus()).isEqualTo(200);
    List<Long> fiftyOne = new ArrayList<>(fifty);
    fiftyOne.add(kbA);
    assertError(create(admin, Map.of("kbIds", fiftyOne)), 400, 40001);
  }

  @Test
  void theTitleIsNormalizedAndLimitedTo200Characters() throws Exception {
    long kb = kbA;
    MvcResult spaced = create(alice, Map.of("title", "  我的 \n  问题\t", "kbIds", List.of(kb)));
    assertThat(read(spaced, "$.data.title")).isEqualTo("我的 问题");

    MvcResult blank = create(alice, Map.of("title", "  \n ", "kbIds", List.of(kb)));
    assertThat(read(blank, "$.data.title")).isEqualTo("null");

    MvcResult max = create(alice, Map.of("title", "题".repeat(200), "kbIds", List.of(kb)));
    assertThat(read(max, "$.data.title")).hasSize(200);

    assertError(create(alice, Map.of("title", "题".repeat(201), "kbIds", List.of(kb))), 400, 40001);
  }

  @Test
  void creatingRequiresLogin() throws Exception {
    assertError(create(null, Map.of("kbIds", List.of(kbA))), 401, 40101);
  }

  // ------------------------------------------------------------------ 列表

  @Test
  void theListHoldsOnlyMyConversationsWithTheMostRecentlyActiveFirst() throws Exception {
    long c1 = createFor(alice, kbA);
    long c2 = createFor(alice, kbA);
    long c3 = createFor(alice, kbB);
    createFor(bob, kbA);

    assertThat(listedIds(alice, "")).containsExactly(str(c3), str(c2), str(c1));

    touch(c1);
    assertThat(listedIds(alice, "")).containsExactly(str(c1), str(c3), str(c2));
  }

  @Test
  void deletedConversationsAreNotListed() throws Exception {
    long c1 = createFor(alice, kbA);
    long c2 = createFor(alice, kbA);
    assertThat(send(delete("/api/v1/conversations/" + c1), alice, null).getResponse().getStatus())
        .isEqualTo(200);

    assertThat(listedIds(alice, "")).containsExactly(str(c2));
  }

  @Test
  void theListIsPaged() throws Exception {
    long c1 = createFor(alice, kbA);
    long c2 = createFor(alice, kbA);
    long c3 = createFor(alice, kbA);

    MvcResult second = getWith("/api/v1/conversations?page=2&size=2", alice);
    assertThat(strings(second, "$.data.items[*].id")).containsExactly(str(c1));
    assertThat(read(second, "$.data.total")).isEqualTo("3");
    assertThat(read(second, "$.data.page")).isEqualTo("2");
    assertThat(read(second, "$.data.size")).isEqualTo("2");
    assertThat(listedIds(alice, "?size=2")).containsExactly(str(c3), str(c2));

    assertError(getWith("/api/v1/conversations?size=0", alice), 400, 40001);
    assertError(getWith("/api/v1/conversations?size=101", alice), 400, 40001);
    assertError(getWith("/api/v1/conversations?page=0", alice), 400, 40001);
    assertThat(getWith("/api/v1/conversations?size=100", alice).getResponse().getStatus())
        .isEqualTo(200);
  }

  @Test
  void theDefaultPageSizeIs20() throws Exception {
    createFor(alice, kbA);
    assertThat(read(getWith("/api/v1/conversations", alice), "$.data.size")).isEqualTo("20");
  }

  @Test
  void knowledgeBaseIdsBeyondTheIntRangeSurviveTheRoundTrip() throws Exception {
    long big = 4_294_967_296L;
    jdbc.update(
        "INSERT INTO conversation (user_id, kb_ids) VALUES (?, ?::bigint[])",
        aliceId,
        "{" + big + "," + (big + 1) + "}");

    MvcResult result = getWith("/api/v1/conversations", alice);

    assertThat(strings(result, "$.data.items[0].kbIds")).containsExactly(str(big), str(big + 1));
  }

  @Test
  void aListItemShowsTitleAndKnowledgeBases() throws Exception {
    create(alice, Map.of("title", "部署问题", "kbIds", List.of(kbA, kbB)));

    MvcResult result = getWith("/api/v1/conversations", alice);
    assertThat(read(result, "$.data.items[0].title")).isEqualTo("部署问题");
    assertThat(strings(result, "$.data.items[0].kbIds")).containsExactly(str(kbA), str(kbB));
    assertThat(read(result, "$.data.items[0].createdAt")).isNotBlank();
  }

  // ------------------------------------------------------------------ 消息

  @Test
  void messagesComeBackInOrderWithCitationsAndWithoutTokenUsage() throws Exception {
    long conversation = createFor(alice, kbA);
    long q = addMessage(conversation, "user", "怎么装？", "OK");
    long a =
        jdbc.queryForObject(
            "INSERT INTO message (conversation_id, role, content, citations, prompt_tokens, "
                + "completion_tokens, latency_ms, status) "
                + "VALUES (?, 'assistant', '先下载 [1]', ?::jsonb, 100, 20, 850, 'OK') RETURNING id",
            Long.class,
            conversation,
            "[{\"index\":1,\"chunkId\":\"7\",\"docName\":\"手册.pdf\",\"pageNo\":3}]");
    long failed = addMessage(conversation, "assistant", "半截", "ERROR");
    // 同一个人的另一个会话、别人的会话里的消息，不能出现在这里
    addMessage(createFor(alice, kbA), "user", "另一个会话", "OK");
    addMessage(createFor(bob, kbA), "user", "别人的会话", "OK");

    MvcResult result = getWith("/api/v1/conversations/" + conversation + "/messages", alice);

    assertThat(result.getResponse().getStatus()).isEqualTo(200);
    assertThat(strings(result, "$.data.items[*].id")).containsExactly(str(q), str(a), str(failed));
    assertThat(read(result, "$.data.total")).isEqualTo("3");
    assertThat(read(result, "$.data.items[0].role")).isEqualTo("user");
    assertThat(read(result, "$.data.items[0].content")).isEqualTo("怎么装？");
    assertThat(read(result, "$.data.items[0].citations")).isEqualTo("null");
    assertThat(read(result, "$.data.items[1].citations[0].docName")).isEqualTo("手册.pdf");
    assertThat(read(result, "$.data.items[1].citations[0].index")).isEqualTo("1");
    assertThat(read(result, "$.data.items[1].latencyMs")).isEqualTo("850");
    assertThat(read(result, "$.data.items[1].status")).isEqualTo("OK");
    assertThat(read(result, "$.data.items[2].status")).isEqualTo("ERROR");
    assertThat(read(result, "$.data.items[2].citations")).isEqualTo("null");
    assertThat(body(result)).doesNotContain("promptTokens").doesNotContain("completionTokens");
  }

  @Test
  void messagesArePagedWithDefaultSize50AndMax200() throws Exception {
    long conversation = createFor(alice, kbA);
    jdbc.update(
        "INSERT INTO message (conversation_id, role, content) "
            + "SELECT ?, 'user', 'm' || g FROM generate_series(1, 60) g",
        conversation);
    String url = "/api/v1/conversations/" + conversation + "/messages";

    MvcResult first = getWith(url, alice);
    assertThat(strings(first, "$.data.items")).hasSize(50);
    assertThat(read(first, "$.data.size")).isEqualTo("50");
    assertThat(read(first, "$.data.total")).isEqualTo("60");
    assertThat(read(first, "$.data.items[0].content")).isEqualTo("m1");

    MvcResult second = getWith(url + "?page=2", alice);
    assertThat(strings(second, "$.data.items")).hasSize(10);
    assertThat(read(second, "$.data.items[0].content")).isEqualTo("m51");

    assertThat(getWith(url + "?size=200", alice).getResponse().getStatus()).isEqualTo(200);
    assertError(getWith(url + "?size=201", alice), 400, 40001);
    assertError(getWith(url + "?size=0", alice), 400, 40001);
  }

  @Test
  void onlyTheOwnerCanReadMessages() throws Exception {
    long conversation = createFor(alice, kbA);
    addMessage(conversation, "user", "私人问题", "OK");
    String url = "/api/v1/conversations/" + conversation + "/messages";

    assertError(getWith(url, bob), 404, 40400);
    // 会话是个人数据，ADMIN 也不能读
    assertError(getWith(url, admin), 404, 40400);
    assertError(getWith("/api/v1/conversations/999999/messages", alice), 404, 40400);
    assertError(getWith(url, null), 401, 40101);
    assertThat(getWith(url, alice).getResponse().getStatus()).isEqualTo(200);
  }

  // ------------------------------------------------------------------ 删除

  @Test
  void deletingIsSoftAndOnlyForTheOwner() throws Exception {
    long conversation = createFor(alice, kbA);
    addMessage(conversation, "user", "q", "OK");
    String url = "/api/v1/conversations/" + conversation;

    // 别人（含 ADMIN）删不了，也不会知道它存在
    assertError(send(delete(url), bob, null), 404, 40400);
    assertError(send(delete(url), admin, null), 404, 40400);
    assertError(send(delete(url), null, null), 401, 40101);
    assertThat(listedIds(alice, "")).containsExactly(str(conversation));

    MvcResult deleted = send(delete(url), alice, null);
    assertThat(deleted.getResponse().getStatus()).isEqualTo(200);
    assertThat(read(deleted, "$.code")).isEqualTo("0");

    assertThat(listedIds(alice, "")).isEmpty();
    assertError(getWith(url + "/messages", alice), 404, 40400);
    assertError(send(delete(url), alice, null), 404, 40400);
    // 软删除：行和消息都还在
    assertThat(count("SELECT count(*) FROM conversation WHERE id = ? AND deleted", conversation))
        .isEqualTo(1);
    assertThat(count("SELECT count(*) FROM message WHERE conversation_id = ?", conversation))
        .isEqualTo(1);
  }

  @Test
  void deletingAMissingConversationIs40400() throws Exception {
    assertError(send(delete("/api/v1/conversations/999999"), alice, null), 404, 40400);
  }

  @Test
  void aNonNumericIdIsAValidationError() throws Exception {
    assertThat(getWith("/api/v1/conversations/abc/messages", alice).getResponse().getStatus())
        .isEqualTo(400);
  }

  private static String str(long id) {
    return Long.toString(id);
  }
}
