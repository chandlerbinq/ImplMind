package com.implmind.server.chat;

import static com.implmind.server.StubAiServer.citations;
import static com.implmind.server.StubAiServer.done;
import static com.implmind.server.StubAiServer.token;
import static org.assertj.core.api.Assertions.assertThat;

import com.implmind.server.ApiTestSupport;
import com.implmind.server.chat.service.SseEventReader;
import com.implmind.server.chat.service.SseEventReader.Event;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import tools.jackson.databind.JsonNode;

/**
 * 真实的 Tomcat 上的流式输出（ADR 0015）。MockMvc 把响应攒在内存里，看不出事件是不是逐个到达，也模拟不了真正的客户端断开； 这里用真实的 HTTP
 * 客户端读响应，记录每个事件到达的时间。Python 仍由桩服务充当，以便控制发送的时间。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class ChatStreamingTest extends ApiTestSupport {

  @LocalServerPort int port;

  private final HttpClient http =
      HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();

  private long aliceId;
  private long conversation;
  private String token;

  @BeforeEach
  void setUp() throws Exception {
    aliceId = createUser("alice", PASSWORD, "MEMBER", true);
    long rootId = createUser("root", PASSWORD, "ADMIN", true);
    long kb =
        jdbc.queryForObject(
            "INSERT INTO knowledge_base (name, created_by) VALUES ('A', ?) RETURNING id",
            Long.class,
            rootId);
    jdbc.update(
        "INSERT INTO kb_member (kb_id, user_id, role) VALUES (?, ?, 'VIEWER')", kb, aliceId);
    conversation =
        jdbc.queryForObject(
            "INSERT INTO conversation (user_id, kb_ids) VALUES (?, ARRAY[?]::bigint[]) RETURNING id",
            Long.class,
            aliceId,
            kb);
    token = login("alice");
  }

  // ------------------------------------------------------------------ 辅助

  private URI uri(String path) {
    return URI.create("http://localhost:" + port + path);
  }

  private String login(String username) throws Exception {
    HttpRequest request =
        HttpRequest.newBuilder(uri("/api/v1/auth/login"))
            .header("Content-Type", "application/json")
            .POST(
                BodyPublishers.ofString(
                    json.writeValueAsString(Map.of("username", username, "password", PASSWORD))))
            .build();
    HttpResponse<String> response = http.send(request, BodyHandlers.ofString());
    assertThat(response.statusCode()).isEqualTo(200);
    return json.readTree(response.body()).path("data").path("accessToken").asString();
  }

  private HttpRequest chatRequest(long conversationId, String query) throws Exception {
    return HttpRequest.newBuilder(uri("/api/v1/conversations/" + conversationId + "/chat"))
        .header("Content-Type", "application/json")
        .header("Authorization", "Bearer " + token)
        .header("Accept", "text/event-stream")
        .POST(BodyPublishers.ofString(json.writeValueAsString(Map.of("query", query))))
        .build();
  }

  private record Arrival(Event event, long millisSinceStart) {}

  private static List<Arrival> readWithTimes(InputStream in, long startNanos) throws IOException {
    SseEventReader reader = new SseEventReader(in, 1 << 20);
    List<Arrival> arrivals = new ArrayList<>();
    for (Event event = reader.next(); event != null; event = reader.next()) {
      arrivals.add(new Arrival(event, (System.nanoTime() - startNanos) / 1_000_000));
    }
    return arrivals;
  }

  private static long millisSince(long startNanos) {
    return (System.nanoTime() - startNanos) / 1_000_000;
  }

  private List<Map<String, Object>> assistantMessages() {
    return jdbc.queryForList(
        "SELECT content, status FROM message WHERE conversation_id = ? AND role = 'assistant' "
            + "ORDER BY id",
        conversation);
  }

  /** 服务端是在自己的线程里发现客户端断开并收尾的，测试要等它。 */
  private void awaitUntil(java.util.function.BooleanSupplier condition, String what)
      throws InterruptedException {
    long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
    while (!condition.getAsBoolean()) {
      if (System.nanoTime() > deadline) {
        throw new AssertionError("等待超时：" + what);
      }
      Thread.sleep(50);
    }
  }

  // ------------------------------------------------------------------ 测试

  @Test
  void theResponseHeadersArriveBeforeThePythonServiceSaysAnything() throws Exception {
    AI.handle(call -> {
      call.startEventStream();
      Thread.sleep(1500); // Python 在检索、等大模型：这段时间里前端什么也收不到
      call.sendAll(token("好"), citations(List.of()), done(1, 1, 1500));
      call.finish();
    });
    long start = System.nanoTime();

    HttpResponse<InputStream> response =
        http.send(chatRequest(conversation, "q"), BodyHandlers.ofInputStream());
    long headersAfter = millisSince(start);

    assertThat(response.statusCode()).isEqualTo(200);
    assertThat(response.headers().firstValue("Content-Type").orElse(""))
        .startsWith("text/event-stream");
    assertThat(response.headers().firstValue("X-Accel-Buffering")).contains("no");
    assertThat(response.headers().firstValue("Cache-Control")).contains("no-cache");
    assertThat(response.headers().firstValue("X-Trace-Id")).isPresent();
    // 响应头先于第一个事件到达：等第一个 token 的那 1.5 秒里，前端和 nginx 已经知道连接是活的
    assertThat(headersAfter).as("响应头到达的时间").isLessThan(1000);

    try (InputStream in = response.body()) {
      List<Arrival> arrivals = readWithTimes(in, start);
      assertThat(arrivals.get(0).event().name()).isEqualTo("token");
      assertThat(arrivals.get(0).millisSinceStart()).as("第一个 token 到达的时间").isGreaterThan(1300);
    }
  }

  @Test
  void eventsArriveOneByOneAsPythonProducesThemNotAllAtTheEnd() throws Exception {
    AI.handle(call -> {
      call.startEventStream();
      for (String text : List.of("一", "二", "三", "四", "五")) {
        call.send(token(text));
        Thread.sleep(300);
      }
      call.sendAll(citations(List.of()), done(1, 1, 1500));
      call.finish();
    });
    long start = System.nanoTime();

    HttpResponse<InputStream> response =
        http.send(chatRequest(conversation, "q"), BodyHandlers.ofInputStream());
    List<Arrival> arrivals;
    try (InputStream in = response.body()) {
      arrivals = readWithTimes(in, start);
    }

    assertThat(arrivals.stream().map(a -> a.event().name()))
        .containsExactly("token", "token", "token", "token", "token", "citations", "done");
    for (int i = 1; i < 5; i++) {
      long gap = arrivals.get(i).millisSinceStart() - arrivals.get(i - 1).millisSinceStart();
      assertThat(gap).as("第 %d 个和第 %d 个 token 之间的间隔", i, i + 1).isGreaterThan(200);
    }
    // 第一个 token 比最后一个早到至少一秒：没有攒到最后
    assertThat(arrivals.get(4).millisSinceStart() - arrivals.get(0).millisSinceStart())
        .isGreaterThan(1000);
    // done 里的 messageId 是真实保存的那条
    JsonNode done = json.readTree(arrivals.get(6).event().data());
    assertThat(done.path("messageId").asString())
        .isEqualTo(
            jdbc.queryForObject(
                "SELECT id::text FROM message WHERE conversation_id = ? AND role = 'assistant'",
                String.class,
                conversation));
  }

  @Test
  void aClientThatHangsUpMidAnswerStopsPythonAndKeepsWhatWasDelivered() throws Exception {
    AI.handle(call -> {
      call.startEventStream();
      call.send(token("开头"));
      while (true) {
        call.send(token("。"));
        Thread.sleep(100);
      }
    });
    long start = System.nanoTime();

    HttpResponse<InputStream> response =
        http.send(chatRequest(conversation, "q"), BodyHandlers.ofInputStream());
    InputStream in = response.body();
    SseEventReader reader = new SseEventReader(in, 1 << 20);
    Event first = reader.next();
    assertThat(first.name()).isEqualTo("token");
    assertThat(json.readTree(first.data()).path("text").asString()).isEqualTo("开头");
    assertThat(millisSince(start)).isLessThan(5000);

    in.close(); // 前端关掉页面

    assertThat(AI.awaitAborted(10_000)).as("到 Python 的连接应当被关闭").isTrue();
    awaitUntil(() -> !assistantMessages().isEmpty(), "保存失败的回答");
    List<Map<String, Object>> assistants = assistantMessages();
    assertThat(assistants).hasSize(1);
    assertThat(assistants.get(0).get("status")).isEqualTo("ERROR");
    assertThat((String) assistants.get(0).get("content")).startsWith("开头");
    awaitUntil(() -> !redis.hasKey("chat:lock:" + conversation), "释放会话锁");
  }

  @Test
  void aRefusedQuestionIsAnOrdinaryJsonErrorOnTheRealServerToo() throws Exception {
    long bobId = createUser("bob", PASSWORD, "MEMBER", true);
    String bobToken = login("bob");
    HttpRequest request =
        HttpRequest.newBuilder(uri("/api/v1/conversations/" + conversation + "/chat"))
            .header("Content-Type", "application/json")
            .header("Authorization", "Bearer " + bobToken)
            .POST(BodyPublishers.ofString("{\"query\":\"q\"}"))
            .build();

    HttpResponse<String> response = http.send(request, BodyHandlers.ofString());

    assertThat(response.statusCode()).isEqualTo(404);
    assertThat(response.headers().firstValue("Content-Type").orElse(""))
        .startsWith("application/json");
    JsonNode body = json.readTree(response.body());
    assertThat(body.path("code").asInt()).isEqualTo(40400);
    assertThat(body.path("traceId").asString())
        .isNotBlank()
        .isEqualTo(response.headers().firstValue("X-Trace-Id").orElseThrow());
    assertThat(AI.requests()).isEmpty();
    assertThat(bobId).isPositive();
  }
}
