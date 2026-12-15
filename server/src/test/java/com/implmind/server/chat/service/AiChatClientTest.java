package com.implmind.server.chat.service;

import static com.implmind.server.StubAiServer.citation;
import static com.implmind.server.StubAiServer.citations;
import static com.implmind.server.StubAiServer.done;
import static com.implmind.server.StubAiServer.token;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.implmind.server.StubAiServer;
import com.implmind.server.chat.AiProperties;
import com.implmind.server.chat.ChatProperties;
import com.implmind.server.chat.service.AiCallException.Kind;
import com.implmind.server.chat.service.SseEventReader.Event;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** 调用 Python 的客户端：请求头、事件读取、失败映射和两道期限（ADR 0013）。桩服务见 {@link StubAiServer}。 */
@Timeout(value = 30, unit = TimeUnit.SECONDS)
class AiChatClientTest {

  private static final String TOKEN = "0123456789abcdef";
  private static final String BODY = "{\"query\":\"怎么装\",\"kbIds\":[1],\"history\":[]}";

  private static StubAiServer stub;
  private final List<AiChatClient> created = new ArrayList<>();

  @BeforeAll
  static void startStub() {
    stub = StubAiServer.start();
  }

  @AfterAll
  static void stopStub() {
    stub.close();
  }

  @BeforeEach
  void resetStub() {
    stub.reset();
  }

  @AfterEach
  void shutDownClients() {
    created.forEach(AiChatClient::shutdown);
  }

  private AiChatClient client(String baseUrl, Duration firstToken, Duration total) {
    AiChatClient client =
        new AiChatClient(
            new AiProperties(baseUrl, TOKEN, Duration.ofSeconds(2)),
            new ChatProperties(20, firstToken, total));
    created.add(client);
    return client;
  }

  private AiChatClient client(Duration firstToken, Duration total) {
    return client(stub.url(), firstToken, total);
  }

  private AiChatClient client() {
    return client(Duration.ofSeconds(5), Duration.ofSeconds(10));
  }

  private void respondWith(String... events) {
    stub.handle(call -> {
      call.startEventStream();
      call.sendAll(events);
      call.finish();
    });
  }

  // ------------------------------------------------------------------ 请求

  @Test
  void sendsTheRequestWithTheInternalHeaders() throws Exception {
    respondWith(token("好"), done(1, 2, 3));

    try (AiStream stream = client().open(BODY, "trace-abc_1")) {
      assertThat(stream.next()).isNotNull();
    }

    assertThat(stub.requests()).hasSize(1);
    StubAiServer.Received request = stub.requests().get(0);
    assertThat(request.method()).isEqualTo("POST");
    assertThat(request.path()).isEqualTo("/internal/chat");
    assertThat(request.body()).isEqualTo(BODY);
    assertThat(request.headers())
        .containsEntry("x-internal-token", TOKEN)
        .containsEntry("x-trace-id", "trace-abc_1")
        .containsEntry("content-type", "application/json")
        .containsEntry("accept", "text/event-stream");
    // 不尝试升级到 h2c：Uvicorn 不支持
    assertThat(request.headers()).doesNotContainKey("upgrade").doesNotContainKey("http2-settings");
  }

  @Test
  void leavesOutTheTraceHeaderWhenThereIsNone() throws Exception {
    respondWith(done(null, null, 1));

    try (AiStream stream = client().open(BODY, null)) {
      stream.next();
    }

    assertThat(stub.requests().get(0).headers()).doesNotContainKey("x-trace-id");
  }

  // ------------------------------------------------------------------ 读取

  @Test
  void readsEventsInOrderAndThenReportsTheEnd() throws Exception {
    respondWith(
        token("先"), token("下载"), citations(List.of(citation(1, "手册.pdf", "内容"))), done(10, 5, 123));

    try (AiStream stream = client().open(BODY, "t")) {
      assertThat(stream.next()).isEqualTo(new Event("token", "{\"text\":\"先\"}"));
      assertThat(stream.next().name()).isEqualTo("token");
      assertThat(stream.next().name()).isEqualTo("citations");
      Event done = stream.next();
      assertThat(done.name()).isEqualTo("done");
      assertThat(done.data()).contains("\"latencyMs\":123");
      assertThat(stream.next()).isNull();
    }
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "text/event-stream",
        "text/event-stream; charset=utf-8",
        "Text/Event-Stream; charset=UTF-8"
      })
  void acceptsTheContentTypesPythonActuallySends(String contentType) throws Exception {
    stub.handle(call -> {
      call.startEventStream(contentType);
      call.send(done(1, 1, 1));
      call.finish();
    });

    try (AiStream stream = client().open(BODY, "t")) {
      assertThat(stream.next().name()).isEqualTo("done");
    }
  }

  // ------------------------------------------------------------------ 失败

  @ParameterizedTest
  @ValueSource(ints = {401, 404, 422, 500, 503})
  void aStatusOtherThan200IsUnavailableAndTheBodyIsNotExposed(int status) {
    stub.handle(call -> call.respond(status, "application/json", "{\"detail\":\"内部细节-secret\"}"));

    assertThatThrownBy(() -> client().open(BODY, "t"))
        .isInstanceOfSatisfying(
            AiCallException.class, e -> assertThat(e.kind()).isEqualTo(Kind.UNAVAILABLE))
        .hasMessageNotContaining("secret");
  }

  @Test
  void anErrorStatusIsRejectedEvenWhenTheResponseClaimsToBeAnEventStream() {
    stub.handle(call -> call.respond(500, "text/event-stream", "event: done\ndata: {}\n\n"));

    assertThatThrownBy(() -> client().open(BODY, "t"))
        .isInstanceOfSatisfying(
            AiCallException.class, e -> assertThat(e.kind()).isEqualTo(Kind.UNAVAILABLE));
  }

  @Test
  void aConnectionThatCannotBeEstablishedInTimeIsUnavailableNotAModelTimeout() throws Exception {
    // 监听队列塞满之后，新的连接得不到响应，卡在握手：这是"服务连不上"（50001），不是"模型响应超时"（50002）
    try (ServerSocket saturated = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
      List<Socket> fillers = new ArrayList<>();
      try {
        boolean saturatedNow = false;
        for (int i = 0; i < 20 && !saturatedNow; i++) {
          Socket probe = new Socket();
          fillers.add(probe);
          try {
            probe.connect(saturated.getLocalSocketAddress(), 300);
          } catch (SocketTimeoutException e) {
            saturatedNow = true;
          }
        }
        assumeTrue(saturatedNow, "这台机器上塞不满监听队列，没法制造握手超时");

        AiChatClient client =
            new AiChatClient(
                new AiProperties(
                    "http://127.0.0.1:" + saturated.getLocalPort(), TOKEN, Duration.ofMillis(400)),
                new ChatProperties(20, Duration.ofSeconds(5), Duration.ofSeconds(10)));
        created.add(client);

        assertThatThrownBy(() -> client.open(BODY, "t"))
            .isInstanceOfSatisfying(
                AiCallException.class, e -> assertThat(e.kind()).isEqualTo(Kind.UNAVAILABLE));
      } finally {
        for (Socket filler : fillers) {
          filler.close();
        }
      }
    }
  }

  @Test
  void aResponseThatIsNotAnEventStreamIsUnavailable() {
    stub.handle(call -> call.respond(200, "text/html", "<html>网关错误页</html>"));

    assertThatThrownBy(() -> client().open(BODY, "t"))
        .isInstanceOfSatisfying(
            AiCallException.class, e -> assertThat(e.kind()).isEqualTo(Kind.UNAVAILABLE));
  }

  @Test
  void aRefusedConnectionIsUnavailable() throws IOException {
    int closedPort;
    try (ServerSocket socket = new ServerSocket(0)) {
      closedPort = socket.getLocalPort();
    }

    assertThatThrownBy(() ->
            client("http://127.0.0.1:" + closedPort, Duration.ofSeconds(5), Duration.ofSeconds(10))
                .open(BODY, "t"))
        .isInstanceOfSatisfying(
            AiCallException.class, e -> assertThat(e.kind()).isEqualTo(Kind.UNAVAILABLE));
  }

  @Test
  void redirectsAreNotFollowedSoTheTokenGoesNowhereElse() {
    stub.handle(call -> call.redirect(stub.url() + "/elsewhere"));

    assertThatThrownBy(() -> client().open(BODY, "t"))
        .isInstanceOfSatisfying(
            AiCallException.class, e -> assertThat(e.kind()).isEqualTo(Kind.UNAVAILABLE));
    assertThat(stub.requests()).hasSize(1);
  }

  @Test
  void anEventJustUnderOneMebibyteIsAcceptedAndOneJustOverIsUnavailable() throws Exception {
    // 用固定的数字，而不是常量本身：常量被改动时这个测试要失败
    stub.handle(call -> {
      call.startEventStream();
      call.send("event: citations\ndata: " + "a".repeat(1_000_000) + "\n\n");
      call.send("event: citations\ndata: " + "a".repeat(1_100_000) + "\n\n");
      call.finish();
    });

    try (AiStream stream = client().open(BODY, "t")) {
      assertThat(stream.next().data()).hasSize(1_000_000);
      assertThatThrownBy(stream::next)
          .isInstanceOfSatisfying(
              AiCallException.class, e -> assertThat(e.kind()).isEqualTo(Kind.UNAVAILABLE));
    }
  }

  @Test
  void aConnectionDroppedMidStreamIsNotReportedAsACleanEnd() throws Exception {
    stub.handle(call -> {
      call.startEventStreamThatWillBeCut();
      call.send(token("一半"));
      call.dropConnection();
    });

    try (AiStream stream = client().open(BODY, "t")) {
      assertThat(stream.next().name()).isEqualTo("token");
      assertThatThrownBy(stream::next)
          .isInstanceOfSatisfying(
              AiCallException.class, e -> assertThat(e.kind()).isEqualTo(Kind.UNAVAILABLE));
    }
  }

  // ------------------------------------------------------------------ 期限

  @Test
  void noResponseHeadersWithinTheFirstTokenTimeoutIsATimeout() {
    stub.handle(call -> {
      Thread.sleep(3000);
      call.respond(200, "text/event-stream", "");
    });
    long start = System.nanoTime();

    assertThatThrownBy(() -> client(Duration.ofMillis(300), Duration.ofSeconds(5)).open(BODY, "t"))
        .isInstanceOfSatisfying(
            AiCallException.class, e -> assertThat(e.kind()).isEqualTo(Kind.TIMEOUT));

    assertThat(elapsedMillis(start)).isBetween(250L, 2000L);
  }

  @Test
  void noFirstEventWithinTheFirstTokenTimeoutIsATimeoutAndTheUpstreamIsAbandoned()
      throws Exception {
    stub.handle(call -> {
      call.startEventStream();
      call.pingUntilClosed(50); // 只有注释，没有事件
    });
    long start = System.nanoTime();

    try (AiStream stream = client(Duration.ofMillis(400), Duration.ofSeconds(10)).open(BODY, "t")) {
      assertThatThrownBy(stream::next)
          .isInstanceOfSatisfying(
              AiCallException.class, e -> assertThat(e.kind()).isEqualTo(Kind.TIMEOUT));
    }

    assertThat(elapsedMillis(start)).isBetween(350L, 3000L);
    assertThat(stub.awaitAborted(3000)).as("Python 一侧应当感知到连接被关闭").isTrue();
  }

  @Test
  void theTotalTimeoutEndsAStreamThatKeepsProducing() throws Exception {
    stub.handle(call -> {
      call.startEventStream();
      while (true) {
        call.send(token("字"));
        Thread.sleep(100);
      }
    });
    long start = System.nanoTime();

    try (AiStream stream = client(Duration.ofMillis(500), Duration.ofMillis(800)).open(BODY, "t")) {
      assertThatThrownBy(
              () -> {
                while (true) {
                  stream.next();
                }
              })
          .isInstanceOfSatisfying(
              AiCallException.class, e -> assertThat(e.kind()).isEqualTo(Kind.TIMEOUT));
    }

    assertThat(elapsedMillis(start)).isBetween(700L, 3500L);
  }

  @Test
  void theFirstTokenTimerStopsOnceTheFirstEventArrives() throws Exception {
    stub.handle(call -> {
      call.startEventStream();
      Thread.sleep(100);
      call.send(token("早"));
      Thread.sleep(900); // 比首 token 期限（400 毫秒）长，但还没到总期限
      call.send(done(1, 1, 1));
      call.finish();
    });

    try (AiStream stream = client(Duration.ofMillis(400), Duration.ofSeconds(10)).open(BODY, "t")) {
      assertThat(stream.next().name()).isEqualTo("token");
      assertThat(stream.next().name()).isEqualTo("done");
    }
  }

  @Test
  void remainingTimeIsTheLimitMinusWhatWasAlreadySpentButNeverBelowOneMillisecond() {
    Duration fifteen = Duration.ofSeconds(15);

    assertThat(AiChatClient.remaining(fifteen, Duration.ofSeconds(3)))
        .isEqualTo(Duration.ofSeconds(12));
    assertThat(AiChatClient.remaining(fifteen, Duration.ofSeconds(15)))
        .isEqualTo(Duration.ofMillis(1));
    assertThat(AiChatClient.remaining(fifteen, Duration.ofSeconds(20)))
        .isEqualTo(Duration.ofMillis(1));
    assertThat(AiChatClient.remaining(fifteen, Duration.ofMillis(14_999)))
        .isEqualTo(Duration.ofMillis(1));
    assertThat(AiChatClient.remaining(fifteen, Duration.ofMillis(14_998)))
        .isEqualTo(Duration.ofMillis(2));
  }

  @Test
  void noTimerIsLeftBehindOnceTheStreamIsClosed() throws Exception {
    respondWith(token("x"), done(1, 1, 1));
    AiChatClient client = client();

    AiStream stream = client.open(BODY, "t");
    assertThat(client.pendingTimers()).as("首 token 期限和总期限各一个").isEqualTo(2);

    stream.next();
    assertThat(client.pendingTimers()).as("收到第一个事件后，首 token 期限已取消").isEqualTo(1);

    stream.close();
    assertThat(client.pendingTimers()).isZero();

    // 一个事件都没有读到就关闭：两个定时器都要取消
    AiStream unread = client.open(BODY, "t");
    assertThat(client.pendingTimers()).isEqualTo(2);
    unread.close();
    assertThat(client.pendingTimers()).isZero();
  }

  // ------------------------------------------------------------------ 关闭

  @Test
  void closingTheStreamAbortsTheUpstream() throws Exception {
    stub.handle(call -> {
      call.startEventStream();
      call.send(token("开头"));
      call.pingUntilClosed(50);
    });

    AiStream stream = client().open(BODY, "t");
    assertThat(stream.next().name()).isEqualTo("token");
    stream.close();

    assertThat(stub.awaitAborted(3000)).isTrue();
  }

  @Test
  void closingTwiceIsHarmlessAndReadingAfterCloseFails() throws Exception {
    respondWith(token("x"), done(1, 1, 1));
    AiStream stream = client().open(BODY, "t");

    stream.close();
    stream.close();

    assertThatThrownBy(stream::next)
        .isInstanceOfSatisfying(
            AiCallException.class, e -> assertThat(e.kind()).isEqualTo(Kind.UNAVAILABLE));
  }

  private static long elapsedMillis(long startNanos) {
    return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
  }
}
