package com.implmind.server.chat;

import static com.implmind.server.StubAiServer.citation;
import static com.implmind.server.StubAiServer.citations;
import static com.implmind.server.StubAiServer.done;
import static com.implmind.server.StubAiServer.error;
import static com.implmind.server.StubAiServer.event;
import static com.implmind.server.StubAiServer.token;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.implmind.server.ApiTestSupport;
import com.implmind.server.StubAiServer.Received;
import com.implmind.server.chat.service.ChatLock;
import com.implmind.server.chat.service.ChatService;
import com.implmind.server.chat.service.SseEventReader;
import com.implmind.server.chat.service.SseEventReader.Event;
import com.implmind.server.common.exception.BusinessException;
import com.implmind.server.security.AuthUser;
import java.io.ByteArrayInputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;

/**
 * 提问：预检、转发、落库、历史、失败与超时（ADR 0013）。Python 由 {@link ApiTestSupport#AI} 桩服务充当；服务层的"前端断开"见 {@link
 * ChatDisconnectTest}。
 */
class ChatIntegrationTest extends ApiTestSupport {

  @Autowired ChatLock chatLock;
  @Autowired ChatService chatService;

  private long rootId;
  private long aliceId;
  private long bobId;
  private long kbA; // alice VIEWER，bob VIEWER
  private long kbB; // alice MANAGER
  private String admin;
  private String alice;
  private String bob;

  @BeforeEach
  void setUp() throws Exception {
    rootId = createUser("root", PASSWORD, "ADMIN", true);
    aliceId = createUser("alice", PASSWORD, "MEMBER", true);
    bobId = createUser("bob", PASSWORD, "MEMBER", true);
    kbA = createKb("A");
    kbB = createKb("B");
    addMember(kbA, aliceId, "VIEWER");
    addMember(kbA, bobId, "VIEWER");
    addMember(kbB, aliceId, "MANAGER");
    admin = accessTokenOf("root", PASSWORD);
    alice = accessTokenOf("alice", PASSWORD);
    bob = accessTokenOf("bob", PASSWORD);
    answerNormally();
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

  private long newConversation(String token, Object... kbIds) throws Exception {
    MvcResult result = send(post("/api/v1/conversations"), token, Map.of("kbIds", List.of(kbIds)));
    assertThat(result.getResponse().getStatus()).as(body(result)).isEqualTo(200);
    return Long.parseLong(read(result, "$.data.id"));
  }

  private MvcResult chat(String token, long conversation, String query) throws Exception {
    return send(
        post("/api/v1/conversations/" + conversation + "/chat"), token, Map.of("query", query));
  }

  private MvcResult chatRaw(String token, long conversation, String rawJson) throws Exception {
    return send(post("/api/v1/conversations/" + conversation + "/chat"), token, rawJson);
  }

  /** Python 的回答：两段文字、一条引用、用量。 */
  private void answerNormally() {
    answerWith(
        token("先下载"),
        token(" [1]"),
        citations(List.of(citation(1, "手册.pdf", "安装步骤：先下载安装包"))),
        done(100, 20, 850));
  }

  private void answerWith(String... events) {
    AI.handle(call -> {
      call.startEventStream();
      call.sendAll(events);
      call.finish();
    });
  }

  private List<Event> events(MvcResult result) throws Exception {
    SseEventReader reader =
        new SseEventReader(
            new ByteArrayInputStream(result.getResponse().getContentAsByteArray()), 1 << 20);
    List<Event> events = new ArrayList<>();
    for (Event event = reader.next(); event != null; event = reader.next()) {
      events.add(event);
    }
    return events;
  }

  private List<String> names(MvcResult result) throws Exception {
    return events(result).stream().map(Event::name).toList();
  }

  private JsonNode data(Event event) {
    return json.readTree(event.data());
  }

  private List<Map<String, Object>> rows(long conversation) {
    return jdbc.queryForList(
        "SELECT id, role, content, citations::text AS citations, prompt_tokens, "
            + "completion_tokens, latency_ms, status FROM message WHERE conversation_id = ? "
            + "ORDER BY id",
        conversation);
  }

  private JsonNode sentToPython(int index) {
    return json.readTree(AI.requests().get(index).body());
  }

  private int count(String sql, Object... args) {
    return jdbc.queryForObject(sql, Integer.class, args);
  }

  private void assertLockReleased(long conversation) {
    assertThat(redis.hasKey("chat:lock:" + conversation)).as("会话锁应当已释放").isFalse();
  }

  // ------------------------------------------------------------------ 成功

  @Test
  void streamsTheAnswerToTheClientAndSavesBothMessages() throws Exception {
    long conversation = newConversation(alice, kbA);

    MvcResult result = chat(alice, conversation, "怎么安装？");

    assertThat(result.getResponse().getStatus()).isEqualTo(200);
    assertThat(result.getResponse().getContentType())
        .isEqualToIgnoringCase("text/event-stream;charset=UTF-8");
    assertThat(result.getResponse().getHeader("Cache-Control")).isEqualTo("no-cache");
    assertThat(result.getResponse().getHeader("X-Accel-Buffering")).isEqualTo("no");
    assertThat(result.getResponse().getHeader("X-Trace-Id")).isNotBlank();

    List<Event> events = events(result);
    assertThat(events.stream().map(Event::name).toList())
        .containsExactly("token", "token", "citations", "done");
    assertThat(data(events.get(0)).path("text").asString()).isEqualTo("先下载");
    assertThat(data(events.get(1)).path("text").asString()).isEqualTo(" [1]");
    JsonNode items = data(events.get(2)).path("items");
    assertThat(items).hasSize(1);
    assertThat(items.get(0).path("docName").asString()).isEqualTo("手册.pdf");
    assertThat(items.get(0).path("content").asString()).isEqualTo("安装步骤：先下载安装包");

    List<Map<String, Object>> saved = rows(conversation);
    assertThat(saved).hasSize(2);
    assertThat(saved.get(0)).containsEntry("role", "user").containsEntry("content", "怎么安装？");
    assertThat(saved.get(0)).containsEntry("status", "OK");
    assertThat(saved.get(1))
        .containsEntry("role", "assistant")
        .containsEntry("content", "先下载 [1]")
        .containsEntry("status", "OK")
        .containsEntry("prompt_tokens", 100)
        .containsEntry("completion_tokens", 20)
        .containsEntry("latency_ms", 850);

    // done：messageId 是刚保存的那条助手消息，用量和耗时原样转发
    JsonNode done = data(events.get(3));
    assertThat(done.path("messageId").asString()).isEqualTo(saved.get(1).get("id").toString());
    assertThat(done.path("usage").path("promptTokens").asInt()).isEqualTo(100);
    assertThat(done.path("usage").path("completionTokens").asInt()).isEqualTo(20);
    assertThat(done.path("latencyMs").asInt()).isEqualTo(850);

    // 引用保存的是 items 数组，不是事件外壳
    JsonNode storedCitations = json.readTree((String) saved.get(1).get("citations"));
    assertThat(storedCitations.isArray()).isTrue();
    assertThat(storedCitations.get(0).path("docName").asString()).isEqualTo("手册.pdf");
    assertThat(saved.get(0).get("citations")).isNull();
    assertLockReleased(conversation);
  }

  @Test
  void theMessageHistoryShowsWhatWasStreamed() throws Exception {
    long conversation = newConversation(alice, kbA);
    chat(alice, conversation, "怎么安装？");

    MvcResult result = getWith("/api/v1/conversations/" + conversation + "/messages", alice);

    assertThat(read(result, "$.data.items[1].content")).isEqualTo("先下载 [1]");
    assertThat(read(result, "$.data.items[1].citations[0].docName")).isEqualTo("手册.pdf");
    assertThat(read(result, "$.data.items[1].latencyMs")).isEqualTo("850");
  }

  @Test
  void sendsPythonTheInternalTokenTheTraceIdAndTheRightBody() throws Exception {
    long conversation = newConversation(alice, kbB, kbA);

    MvcResult result = chat(alice, conversation, "  怎么安装？  \n");

    Received request = AI.requests().get(0);
    assertThat(request.path()).isEqualTo("/internal/chat");
    assertThat(request.headers())
        .containsEntry("x-internal-token", "test-only-internal-token-0123456789");
    // 同一个 traceId：前端响应头里的和发给 Python 的是一个
    assertThat(request.headers())
        .containsEntry("x-trace-id", result.getResponse().getHeader("X-Trace-Id"));
    JsonNode body = json.readTree(request.body());
    assertThat(body.path("query").asString()).isEqualTo("怎么安装？");
    assertThat(body.path("kbIds").get(0).asLong()).isEqualTo(kbB);
    assertThat(body.path("kbIds").get(1).asLong()).isEqualTo(kbA);
    assertThat(body.path("kbIds").get(0).isNumber()).isTrue();
    assertThat(body.path("history").isArray()).isTrue();
    assertThat(body.path("history")).isEmpty();
    assertThat(body.propertyNames()).containsExactlyInAnyOrder("query", "kbIds", "history");
  }

  @Test
  void aTraceIdSentByTheCallerIsPassedOnToPython() throws Exception {
    long conversation = newConversation(alice, kbA);

    MvcResult result =
        send(
            post("/api/v1/conversations/" + conversation + "/chat")
                .header("X-Trace-Id", "trace-42"),
            alice,
            Map.of("query", "q"));

    assertThat(result.getResponse().getHeader("X-Trace-Id")).isEqualTo("trace-42");
    assertThat(AI.requests().get(0).headers()).containsEntry("x-trace-id", "trace-42");
  }

  @Test
  void anAdminCanAskOverAnyKnowledgeBase() throws Exception {
    long conversation = newConversation(admin, kbA, kbB);

    MvcResult result = chat(admin, conversation, "q");

    assertThat(names(result)).endsWith("done");
    assertThat(sentToPython(0).path("kbIds")).hasSize(2);
  }

  @Test
  void theFirstQuestionBecomesTheTitleOnlyWhenThereIsNone() throws Exception {
    long conversation = newConversation(alice, kbA);
    chat(alice, conversation, "  如何把\n应用服务器    部署到生产环境并且配置好反向代理以及负载均衡策略  ");

    assertThat(title(conversation)).isEqualTo("如何把 应用服务器 部署到生产环境并且配置好反向代理以及负载");
    assertThat(title(conversation).codePointCount(0, title(conversation).length())).isEqualTo(30);

    chat(alice, conversation, "第二个问题不改标题");
    assertThat(title(conversation)).startsWith("如何把 应用服务器");

    MvcResult named =
        send(
            post("/api/v1/conversations"),
            alice,
            Map.of("title", "我自己起的名字", "kbIds", List.of(kbA)));
    long namedId = Long.parseLong(read(named, "$.data.id"));
    chat(alice, namedId, "这个问题不会成为标题");
    assertThat(title(namedId)).isEqualTo("我自己起的名字");
  }

  @Test
  void aQuestionOfExactlyThirtyCharactersIsTheWholeTitle() throws Exception {
    long conversation = newConversation(alice, kbA);
    String thirty = "问".repeat(30);

    chat(alice, conversation, thirty + "多余");

    assertThat(title(conversation)).isEqualTo(thirty);
  }

  private String title(long conversation) {
    return jdbc.queryForObject(
        "SELECT title FROM conversation WHERE id = ?", String.class, conversation);
  }

  @Test
  void askingMovesTheConversationToTheTopOfTheList() throws Exception {
    // 两个会话都有自己的标题：提问不会再改标题，会话列表的顺序只取决于"最近活动"
    long older = namedConversation(alice, "较早的", kbA);
    long newer = namedConversation(alice, "较晚的", kbA);
    assertThat(read(getWith("/api/v1/conversations", alice), "$.data.items[0].id"))
        .isEqualTo(Long.toString(newer));

    chat(alice, older, "q");

    assertThat(read(getWith("/api/v1/conversations", alice), "$.data.items[0].id"))
        .isEqualTo(Long.toString(older));
    // 再问一次较晚的，又回到最前面
    chat(alice, newer, "q");
    assertThat(read(getWith("/api/v1/conversations", alice), "$.data.items[0].id"))
        .isEqualTo(Long.toString(newer));
  }

  private long namedConversation(String token, String title, Object... kbIds) throws Exception {
    MvcResult result =
        send(post("/api/v1/conversations"), token, Map.of("title", title, "kbIds", List.of(kbIds)));
    assertThat(result.getResponse().getStatus()).as(body(result)).isEqualTo(200);
    return Long.parseLong(read(result, "$.data.id"));
  }

  @Test
  void usageThatPythonDidNotReportStaysNull() throws Exception {
    answerWith(token("答"), citations(List.of()), done(null, null, 12));
    long conversation = newConversation(alice, kbA);

    MvcResult result = chat(alice, conversation, "q");

    JsonNode done = data(events(result).get(2));
    assertThat(done.path("usage").path("promptTokens").isNull()).isTrue();
    assertThat(done.path("usage").path("completionTokens").isNull()).isTrue();
    Map<String, Object> assistant = rows(conversation).get(1);
    assertThat(assistant.get("prompt_tokens")).isNull();
    assertThat(assistant.get("completion_tokens")).isNull();
    assertThat(assistant).containsEntry("latency_ms", 12);
  }

  @Test
  void anAnswerWithoutAnyRelevantMaterialIsSavedWithEmptyCitations() throws Exception {
    answerWith(token("知识库中没有找到相关内容"), citations(List.of()), done(0, 0, 5));
    long conversation = newConversation(alice, kbA);

    MvcResult result = chat(alice, conversation, "今天天气怎么样？");

    assertThat(names(result)).containsExactly("token", "citations", "done");
    assertThat(data(events(result).get(1)).path("items")).isEmpty();
    Map<String, Object> assistant = rows(conversation).get(1);
    assertThat(assistant)
        .containsEntry("content", "知识库中没有找到相关内容")
        .containsEntry("citations", "[]")
        .containsEntry("status", "OK")
        .containsEntry("prompt_tokens", 0);
  }

  @ParameterizedTest
  @ValueSource(strings = {"-5", "\"fast\"", "null", "1.5", "99999999999"})
  void aLatencyPythonSentBadlyIsReplacedByJavasOwnMeasurement(String badLatency) throws Exception {
    AI.handle(call -> {
      call.startEventStream();
      call.send(token("答"));
      Thread.sleep(300); // Java 自己量到的耗时至少是这么多，和 Python 给的坏值（-5、1.5…）能区分开
      call.sendAll(
          citations(List.of()),
          "event: done\ndata: {\"messageId\":null,\"usage\":{\"promptTokens\":1,"
              + "\"completionTokens\":1},\"latencyMs\":"
              + badLatency
              + "}\n\n");
      call.finish();
    });
    long conversation = newConversation(alice, kbA);

    MvcResult result = chat(alice, conversation, "q");

    int latency = data(events(result).get(2)).path("latencyMs").asInt();
    assertThat(latency).isBetween(250, 10_000);
    assertThat(rows(conversation).get(1)).containsEntry("latency_ms", latency);
  }

  @Test
  void usageAndLatencyOfZeroAreKeptNotTreatedAsMissing() throws Exception {
    answerWith(token("答"), citations(List.of()), done(0, 0, 0));
    long conversation = newConversation(alice, kbA);

    MvcResult result = chat(alice, conversation, "q");

    JsonNode done = data(events(result).get(2));
    assertThat(done.path("usage").path("promptTokens").asInt(-1)).isZero();
    assertThat(done.path("latencyMs").asInt(-1)).isZero();
    assertThat(rows(conversation).get(1))
        .containsEntry("prompt_tokens", 0)
        .containsEntry("completion_tokens", 0)
        .containsEntry("latency_ms", 0);
  }

  @Test
  void aUsageNumberTooBigForTheColumnIsTreatedAsMissing() throws Exception {
    answerWith(
        token("答"),
        citations(List.of()),
        "event: done\ndata: {\"messageId\":null,\"usage\":{\"promptTokens\":99999999999,"
            + "\"completionTokens\":2.0},\"latencyMs\":7}\n\n");
    long conversation = newConversation(alice, kbA);

    MvcResult result = chat(alice, conversation, "q");

    JsonNode done = data(events(result).get(2));
    assertThat(done.path("usage").path("promptTokens").isNull()).isTrue();
    assertThat(done.path("usage").path("completionTokens").isNull()).isTrue();
    assertThat(rows(conversation).get(1).get("prompt_tokens")).isNull();
    assertThat(rows(conversation).get(1).get("completion_tokens")).isNull();
  }

  @Test
  void unknownEventsAreIgnoredAndNotForwarded() throws Exception {
    answerWith(
        event("progress", Map.of("step", "retrieving")),
        token("答"),
        "event: heartbeat\ndata: not even json\n\n",
        citations(List.of()),
        done(1, 1, 1));
    long conversation = newConversation(alice, kbA);

    MvcResult result = chat(alice, conversation, "q");

    assertThat(names(result)).containsExactly("token", "citations", "done");
    assertThat(rows(conversation).get(1)).containsEntry("status", "OK");
  }

  @Test
  void nothingAfterDoneIsForwardedOrSaved() throws Exception {
    answerWith(token("答"), citations(List.of()), done(1, 1, 1), token("多余的"), done(2, 2, 2));
    long conversation = newConversation(alice, kbA);

    MvcResult result = chat(alice, conversation, "q");

    assertThat(names(result)).containsExactly("token", "citations", "done");
    assertThat(rows(conversation)).hasSize(2);
    assertThat(rows(conversation).get(1)).containsEntry("content", "答");
  }

  @Test
  void textWithNulCharactersIsStrippedBeforeItIsSaved() throws Exception {
    answerWith(token("前" + (char) 0 + "后"), citations(List.of()), done(1, 1, 1));
    long conversation = newConversation(alice, kbA);

    chat(alice, conversation, "q");

    assertThat(rows(conversation).get(1))
        .containsEntry("content", "前后")
        .containsEntry("status", "OK");
  }

  // ------------------------------------------------------------------ 历史

  @Test
  void theSecondQuestionCarriesTheFirstQuestionAndAnswer() throws Exception {
    long conversation = newConversation(alice, kbA);
    chat(alice, conversation, "怎么安装？");
    chat(alice, conversation, "那升级呢？");

    JsonNode history = sentToPython(1).path("history");
    assertThat(history).hasSize(2);
    assertThat(history.get(0).path("role").asString()).isEqualTo("user");
    assertThat(history.get(0).path("content").asString()).isEqualTo("怎么安装？");
    assertThat(history.get(1).path("role").asString()).isEqualTo("assistant");
    assertThat(history.get(1).path("content").asString()).isEqualTo("先下载 [1]");
    // 本次提问不在历史里
    assertThat(sentToPython(1).path("query").asString()).isEqualTo("那升级呢？");
  }

  @Test
  void onlyTheLastThreeRoundsAreSent() throws Exception {
    long conversation = newConversation(alice, kbA);
    for (int i = 1; i <= 5; i++) {
      chat(alice, conversation, "问题" + i);
    }

    JsonNode history = sentToPython(4).path("history");
    assertThat(history).hasSize(6);
    assertThat(history.get(0).path("content").asString()).isEqualTo("问题2");
    assertThat(history.get(4).path("content").asString()).isEqualTo("问题4");
    assertThat(sentToPython(3).path("history")).hasSize(6);
    assertThat(sentToPython(2).path("history")).hasSize(4);
  }

  @Test
  void aFailedRoundDoesNotShowUpInTheHistory() throws Exception {
    long conversation = newConversation(alice, kbA);
    chat(alice, conversation, "问题1");
    AI.handle(call -> call.respond(500, "text/plain", "boom"));
    chat(alice, conversation, "问题2会失败");
    answerNormally();

    chat(alice, conversation, "问题3");

    JsonNode history = sentToPython(2).path("history");
    assertThat(history).hasSize(2);
    assertThat(history.get(0).path("content").asString()).isEqualTo("问题1");
  }

  @Test
  void historyOfOneConversationNeverLeaksIntoAnother() throws Exception {
    long first = newConversation(alice, kbA);
    long second = newConversation(alice, kbA);
    chat(alice, first, "只在第一个会话里问过");

    chat(alice, second, "第二个会话的第一个问题");

    assertThat(sentToPython(1).path("history")).isEmpty();
  }

  @Test
  void aVeryLongEarlierAnswerIsCutToWhatPythonAccepts() throws Exception {
    long conversation = newConversation(alice, kbA);
    jdbc.update(
        "INSERT INTO message (conversation_id, role, content, status) VALUES (?, 'user', 'q', 'OK')",
        conversation);
    jdbc.update(
        "INSERT INTO message (conversation_id, role, content, status) VALUES (?, 'assistant', ?, 'OK')",
        conversation,
        "长".repeat(25_000));

    chat(alice, conversation, "继续");

    assertThat(sentToPython(0).path("history").get(1).path("content").asString()).hasSize(20_000);
  }

  // ------------------------------------------------------------------ 检索范围

  @Test
  void searchesOnlyTheKnowledgeBasesThatAreStillAccessible() throws Exception {
    long conversation = newConversation(alice, kbA, kbB);
    // alice 被移出 kbB
    MvcResult removed = send(delete("/api/v1/kbs/" + kbB + "/members/" + aliceId), admin, null);
    assertThat(removed.getResponse().getStatus()).as(body(removed)).isEqualTo(200);

    MvcResult result = chat(alice, conversation, "q");

    assertThat(names(result)).endsWith("done");
    JsonNode kbIds = sentToPython(0).path("kbIds");
    assertThat(kbIds).hasSize(1);
    assertThat(kbIds.get(0).asLong()).isEqualTo(kbA);
  }

  @Test
  void aDeletedKnowledgeBaseIsLeftOutForEveryone() throws Exception {
    long adminConversation = newConversation(admin, kbA, kbB);
    MvcResult deleted = send(delete("/api/v1/kbs/" + kbB), admin, null);
    assertThat(deleted.getResponse().getStatus()).isEqualTo(200);

    chat(admin, adminConversation, "q");

    JsonNode kbIds = sentToPython(0).path("kbIds");
    assertThat(kbIds).hasSize(1);
    assertThat(kbIds.get(0).asLong()).isEqualTo(kbA);
  }

  @Test
  void whenNoKnowledgeBaseIsLeftTheQuestionIsRefusedAndNothingIsSaved() throws Exception {
    long conversation = newConversation(bob, kbA);
    send(delete("/api/v1/kbs/" + kbA + "/members/" + bobId), admin, null);

    MvcResult result = chat(bob, conversation, "q");

    assertError(result, 403, 40301);
    assertThat(AI.requests()).isEmpty();
    assertThat(rows(conversation)).isEmpty();
    assertThat(redis.hasKey("chat:rate:" + bobId)).as("没有通过权限检查，不占限流名额").isFalse();
  }

  // ------------------------------------------------------------------ 预检失败（JSON 错误）

  @Test
  void aQuestionMustNotBeBlank() throws Exception {
    long conversation = newConversation(alice, kbA);

    assertError(chat(alice, conversation, ""), 400, 40001);
    assertError(chat(alice, conversation, "   \n\t "), 400, 40001);
    assertError(chatRaw(alice, conversation, "{}"), 400, 40001);
    assertError(chatRaw(alice, conversation, "{\"query\": null}"), 400, 40001);
    assertError(chatRaw(alice, conversation, "not json"), 400, 40001);
    assertNothingHappened(conversation);
  }

  @Test
  void aQuestionIsLimitedToTwoThousandCharactersNotBytesOrUtf16Units() throws Exception {
    long conversation = newConversation(alice, kbA);

    assertThat(names(chat(alice, conversation, "字".repeat(2000)))).endsWith("done");
    // 2000 个 emoji 是 4000 个 UTF-16 单元、8000 个字节，仍然是 2000 个字符
    assertThat(names(chat(alice, conversation, "😀".repeat(2000)))).endsWith("done");

    assertError(chat(alice, conversation, "字".repeat(2001)), 400, 40001);
    assertError(chat(alice, conversation, "😀".repeat(2001)), 400, 40001);
    assertThat(AI.requests()).hasSize(2);
    // 首尾的空白不算
    assertThat(names(chat(alice, conversation, "  " + "字".repeat(2000) + "  "))).endsWith("done");
  }

  @Test
  void aQuestionWithCharactersThatCannotBeStoredIsRefused() throws Exception {
    long conversation = newConversation(alice, kbA);

    assertError(chatRaw(alice, conversation, "{\"query\": \"a\\u0000b\"}"), 400, 40001);
    assertError(chatRaw(alice, conversation, "{\"query\": \"a\\ud800b\"}"), 400, 40001);
    assertError(chatRaw(alice, conversation, "{\"query\": \"a\\udc00\"}"), 400, 40001);
    assertNothingHappened(conversation);
    // 成对的代理项（emoji）没问题
    assertThat(names(chat(alice, conversation, "好 😀"))).endsWith("done");
  }

  @Test
  void theServiceChecksTheQuestionItselfAndNotOnlyTheControllerDto() throws Exception {
    long conversation = newConversation(alice, kbA);
    AuthUser user = new AuthUser(aliceId, "alice", "ALICE", null, "MEMBER");

    for (String bad :
        new String[] {null, "", "   ", "\n\t", "字".repeat(2001), "a" + (char) 0, "a\ud800"}) {
      assertThatThrownBy(() -> chatService.prepare(user, conversation, bad))
          .isInstanceOfSatisfying(
              BusinessException.class, e -> assertThat(e.errorCode().code()).isEqualTo(40001));
    }
    assertNothingHappened(conversation);
    // 首尾空白被去掉，保存和发给 Python 的都是去掉之后的
    try (var session = chatService.prepare(user, conversation, "  好  ")) {
      assertThat(rows(conversation).get(0)).containsEntry("content", "好");
    }
  }

  private void assertNothingHappened(long conversation) {
    assertThat(AI.requests()).isEmpty();
    assertThat(rows(conversation)).isEmpty();
    assertThat(redis.hasKey("chat:rate:" + aliceId)).as("校验失败不占限流名额").isFalse();
    assertLockReleased(conversation);
  }

  @Test
  void onlyTheOwnerCanAskInAConversation() throws Exception {
    long conversation = newConversation(alice, kbA);

    assertError(chat(bob, conversation, "q"), 404, 40400);
    assertError(chat(admin, conversation, "q"), 404, 40400);
    assertError(chat(alice, 999999, "q"), 404, 40400);
    assertError(chat(null, conversation, "q"), 401, 40101);
    assertThat(AI.requests()).isEmpty();
    assertThat(rows(conversation)).isEmpty();
  }

  @Test
  void aDeletedConversationCannotBeAskedIn() throws Exception {
    long conversation = newConversation(alice, kbA);
    send(delete("/api/v1/conversations/" + conversation), alice, null);

    assertError(chat(alice, conversation, "q"), 404, 40400);
    assertThat(AI.requests()).isEmpty();
  }

  @Test
  void theTwentyFirstQuestionWithinAMinuteIsRefused() throws Exception {
    long conversation = newConversation(alice, kbA);
    long other = newConversation(bob, kbA);
    for (int i = 1; i <= 20; i++) {
      assertThat(names(chat(alice, conversation, "问题" + i))).as("第 " + i + " 次").endsWith("done");
    }

    MvcResult refused = chat(alice, conversation, "第二十一个");

    assertError(refused, 429, 42900);
    assertThat(AI.requests()).hasSize(20);
    assertThat(rows(conversation)).hasSize(40); // 被拒绝的提问没有保存
    assertLockReleased(conversation);
    // 限流是按用户的，别人不受影响
    assertThat(names(chat(bob, other, "bob 的问题"))).endsWith("done");
  }

  @Test
  void theLimitCountsAUsersQuestionsAcrossAllTheirConversations() throws Exception {
    long first = newConversation(alice, kbA);
    long second = newConversation(alice, kbA);
    for (int i = 0; i < 10; i++) {
      chat(alice, first, "甲" + i);
      chat(alice, second, "乙" + i);
    }

    assertError(chat(alice, first, "多一个"), 429, 42900);
    assertError(chat(alice, second, "多一个"), 429, 42900);
  }

  @Test
  void aConversationThatIsAlreadyAnsweringRefusesAnotherQuestion() throws Exception {
    long conversation = newConversation(alice, kbA);
    ChatLock.Lease busy = chatLock.tryAcquire(conversation).orElseThrow();

    MvcResult refused = chat(alice, conversation, "q");

    assertError(refused, 409, 40905);
    assertThat(AI.requests()).isEmpty();
    assertThat(rows(conversation)).isEmpty();
    // 别的会话不受影响
    assertThat(names(chat(alice, newConversation(alice, kbA), "q"))).endsWith("done");
    // 释放之后可以继续
    busy.close();
    assertThat(names(chat(alice, conversation, "q"))).endsWith("done");
  }

  @Test
  void theLockIsReleasedAfterEveryOutcome() throws Exception {
    long conversation = newConversation(alice, kbA);

    chat(alice, conversation, "成功");
    assertLockReleased(conversation);

    AI.handle(call -> call.respond(500, "text/plain", "boom"));
    chat(alice, conversation, "失败");
    assertLockReleased(conversation);

    answerNormally();
    assertThat(names(chat(alice, conversation, "又成功了"))).endsWith("done");
  }

  // ------------------------------------------------------------------ 开始转发之后的失败（SSE error 事件）

  /** 失败的断言：HTTP 200，只有一个 error 事件（之前可能有 token），已保存提问和 ERROR 的回答。 */
  private void assertFailed(
      MvcResult result, long conversation, int code, String message, String partial)
      throws Exception {
    assertThat(result.getResponse().getStatus()).isEqualTo(200);
    List<Event> events = events(result);
    Event last = events.get(events.size() - 1);
    assertThat(last.name()).isEqualTo("error");
    assertThat(data(last).path("code").asInt()).isEqualTo(code);
    assertThat(data(last).path("message").asString()).isEqualTo(message);
    assertThat(events.stream().map(Event::name)).doesNotContain("done");
    assertThat(events.stream().filter(e -> e.name().equals("error"))).hasSize(1);

    List<Map<String, Object>> saved = rows(conversation);
    assertThat(saved).hasSize(2);
    assertThat(saved.get(0)).containsEntry("role", "user").containsEntry("status", "OK");
    assertThat(saved.get(1))
        .containsEntry("role", "assistant")
        .containsEntry("status", "ERROR")
        .containsEntry("content", partial);
    assertThat(saved.get(1).get("citations")).isNull();
    assertThat(saved.get(1).get("latency_ms")).isNull();
    assertLockReleased(conversation);
  }

  @ParameterizedTest
  @ValueSource(ints = {401, 404, 422, 500, 503})
  void whenPythonAnswersWithAnErrorStatusTheClientGetsAnAiUnavailableEvent(int status)
      throws Exception {
    AI.handle(call -> call.respond(status, "application/json", "{\"detail\":\"内部细节-secret\"}"));
    long conversation = newConversation(alice, kbA);

    MvcResult result = chat(alice, conversation, "怎么安装？");

    assertFailed(result, conversation, 50001, "AI 服务不可用", "");
    assertThat(body(result)).doesNotContain("secret");
  }

  @Test
  void whenPythonDropsTheConnectionBeforeAnyEventTheClientGetsAnAiUnavailableEvent()
      throws Exception {
    AI.handle(call -> {
      call.startEventStreamThatWillBeCut();
      call.dropConnection();
    });
    long conversation = newConversation(alice, kbA);

    assertFailed(chat(alice, conversation, "q"), conversation, 50001, "AI 服务不可用", "");
  }

  @Test
  void aStreamThatEndsWithoutDoneKeepsThePartialAnswerAsAnErrorMessage() throws Exception {
    answerWith(token("先"), token("下载"));
    long conversation = newConversation(alice, kbA);

    MvcResult result = chat(alice, conversation, "q");

    assertThat(names(result)).containsExactly("token", "token", "error");
    assertFailed(result, conversation, 50001, "AI 服务不可用", "先下载");
  }

  @Test
  void anErrorEventFromPythonIsForwardedAsIsAndTheAnswerSoFarIsKept() throws Exception {
    answerWith(token("先"), error(50002, "模型调用失败"), token("不会被处理"));
    long conversation = newConversation(alice, kbA);

    MvcResult result = chat(alice, conversation, "q");

    assertThat(names(result)).containsExactly("token", "error");
    assertFailed(result, conversation, 50002, "模型调用失败", "先");
  }

  @ParameterizedTest
  @ValueSource(ints = {50000, 50001, 50002, 50099})
  void anErrorCodeInTheFiftyThousandRangeIsForwarded(int code) throws Exception {
    answerWith(error(code, "上游的说明"));
    long conversation = newConversation(alice, kbA);

    assertFailed(chat(alice, conversation, "q"), conversation, code, "上游的说明", "");
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "{\"code\":40001,\"message\":\"x\"}",
        "{\"code\":50100,\"message\":\"x\"}",
        "{\"code\":49999,\"message\":\"x\"}",
        "{\"code\":\"50002\",\"message\":\"x\"}",
        // 值是整数的小数（50002.0）能被转成 int，所以光靠"能转 int"拦不住，要求必须是整数类型
        "{\"code\":50002.0,\"message\":\"x\"}",
        "{\"code\":50002.5,\"message\":\"x\"}",
        "{\"code\":50002}",
        "{\"code\":50002,\"message\":\"\"}",
        "{\"code\":50002,\"message\":\"   \"}",
        "{\"code\":50002,\"message\":5}",
        "[]",
        "\"x\""
      })
  void anErrorEventThatIsNotWellFormedBecomesAnAiUnavailableEvent(String data) throws Exception {
    answerWith("event: error\ndata: " + data + "\n\n");
    long conversation = newConversation(alice, kbA);

    assertFailed(chat(alice, conversation, "q"), conversation, 50001, "AI 服务不可用", "");
  }

  @Test
  void anUpstreamErrorMessageOfExactlyTwoHundredCharactersIsForwardedButNotOneMore()
      throws Exception {
    String longest = "错".repeat(200);
    answerWith(error(50000, longest));
    long conversation = newConversation(alice, kbA);
    MvcResult ok = chat(alice, conversation, "q");
    assertThat(data(events(ok).get(0)).path("message").asString()).isEqualTo(longest);

    answerWith(error(50000, longest + "错"));
    long second = newConversation(alice, kbA);
    assertFailed(chat(alice, second, "q"), second, 50001, "AI 服务不可用", "");
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "event: token\ndata: {\"nothing\":1}\n\n",
        "event: token\ndata: {\"text\":5}\n\n",
        "event: token\ndata: not-json\n\n",
        "event: token\ndata: [\"a\"]\n\n",
        "event: citations\ndata: {\"items\":{}}\n\n",
        "event: citations\ndata: {\"things\":[]}\n\n",
        "event: citations\ndata: nope\n\n",
        "event: done\ndata: []\n\n",
        "event: done\ndata: nope\n\n"
      })
  void anEventThatDoesNotFollowTheFormatBecomesAnAiUnavailableEvent(String badEvent)
      throws Exception {
    answerWith(badEvent);
    long conversation = newConversation(alice, kbA);

    MvcResult result = chat(alice, conversation, "q");

    assertFailed(result, conversation, 50001, "AI 服务不可用", "");
    // 格式不对的事件本身不能被转发给前端，前端只会看到 error
    assertThat(names(result)).containsExactly("error");
  }

  @Test
  void noFirstEventWithinTheFirstTokenTimeoutIsAModelTimeoutAndPythonIsAbandoned()
      throws Exception {
    AI.handle(call -> {
      call.startEventStream();
      call.pingUntilClosed(100); // 一直活着，但没有事件
    });
    long conversation = newConversation(alice, kbA);
    long start = System.nanoTime();

    MvcResult result = chat(alice, conversation, "q");

    long elapsedMillis = (System.nanoTime() - start) / 1_000_000;
    assertFailed(result, conversation, 50002, "模型响应超时", "");
    assertThat(elapsedMillis).as("首 token 超时是 2 秒").isBetween(1800L, 4000L);
    assertThat(AI.awaitAborted(3000)).as("到 Python 的连接应当被关闭").isTrue();
  }

  @Test
  void aStreamThatKeepsGoingPastTheTotalTimeoutIsCutAndTheTextSoFarIsKept() throws Exception {
    AI.handle(call -> {
      call.startEventStream();
      while (true) {
        call.send(token("字"));
        Thread.sleep(300);
      }
    });
    long conversation = newConversation(alice, kbA);
    long start = System.nanoTime();

    MvcResult result = chat(alice, conversation, "q");

    long elapsedMillis = (System.nanoTime() - start) / 1_000_000;
    List<Event> events = events(result);
    assertThat(events.get(0).name()).isEqualTo("token");
    assertThat(events.get(events.size() - 1).name()).isEqualTo("error");
    assertThat(data(events.get(events.size() - 1)).path("code").asInt()).isEqualTo(50002);
    assertThat(elapsedMillis).as("总超时是 4 秒").isBetween(3800L, 7000L);
    String saved = (String) rows(conversation).get(1).get("content");
    assertThat(saved).isNotEmpty().matches("字+");
    assertThat(saved).hasSize((int) events.stream().filter(e -> e.name().equals("token")).count());
    assertThat(rows(conversation).get(1)).containsEntry("status", "ERROR");
    assertLockReleased(conversation);
  }

  @Test
  void aFailureWhileSavingTheAnswerIsReportedAsAnInternalErrorAndNoDoneIsSent() throws Exception {
    // jsonb 不能存 NUL：用它稳定地制造"保存回答失败"
    answerWith(
        token("答案"),
        citations(List.of(citation(1, "手册.pdf", "含有" + (char) 0 + "的内容"))),
        done(1, 1, 1));
    long conversation = newConversation(alice, kbA);

    MvcResult result = chat(alice, conversation, "q");

    List<Event> events = events(result);
    assertThat(events.stream().map(Event::name)).containsExactly("token", "citations", "error");
    assertThat(data(events.get(2)).path("code").asInt()).isEqualTo(50000);
    assertThat(data(events.get(2)).path("message").asString()).isEqualTo("服务内部错误");
    // 仍然留下一条 ERROR 的回答（不带引用），而不是只有提问
    List<Map<String, Object>> saved = rows(conversation);
    assertThat(saved).hasSize(2);
    assertThat(saved.get(1)).containsEntry("status", "ERROR").containsEntry("content", "答案");
    assertThat(saved.get(1).get("citations")).isNull();
    assertLockReleased(conversation);
  }

  @Test
  void aFailedAnswerShowsUpInTheMessageHistoryAsAnError() throws Exception {
    AI.handle(call -> call.respond(500, "text/plain", "boom"));
    long conversation = newConversation(alice, kbA);
    chat(alice, conversation, "q");

    MvcResult result = getWith("/api/v1/conversations/" + conversation + "/messages", alice);

    assertThat(read(result, "$.data.items[1].status")).isEqualTo("ERROR");
    assertThat(read(result, "$.data.items[1].citations")).isEqualTo("null");
  }

  @Test
  void failuresStillCountAgainstTheRateLimit() throws Exception {
    AI.handle(call -> call.respond(500, "text/plain", "boom"));
    long conversation = newConversation(alice, kbA);
    for (int i = 0; i < 20; i++) {
      chat(alice, conversation, "q" + i);
    }

    assertError(chat(alice, conversation, "多一个"), 429, 42900);
  }
}
