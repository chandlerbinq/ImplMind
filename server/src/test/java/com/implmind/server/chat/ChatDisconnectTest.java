package com.implmind.server.chat;

import static com.implmind.server.StubAiServer.citations;
import static com.implmind.server.StubAiServer.done;
import static com.implmind.server.StubAiServer.token;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

import com.implmind.server.ApiTestSupport;
import com.implmind.server.chat.service.ChatLock;
import com.implmind.server.chat.service.ChatService;
import com.implmind.server.chat.service.ChatSession;
import com.implmind.server.chat.service.SseSink;
import com.implmind.server.security.AuthUser;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.JsonNode;

/** 前端中途断开、写入出错等"只有换掉 SseSink 才能制造"的情况（MockMvc 里的响应不会失败）。直接调用 {@link ChatService}。 */
class ChatDisconnectTest extends ApiTestSupport {

  @Autowired ChatService chatService;
  @Autowired ChatLock chatLock;

  private AuthUser alice;
  private long conversation;

  /** 记录收到的事件，并按需在第 n 次发送（或开始）时失败。 */
  private static final class RecordingSink implements SseSink {
    final List<String> names = new ArrayList<>();
    final List<String> data = new ArrayList<>();
    private final boolean failOnStart;
    private final int failOnSend; // 第几次发送失败，从 1 开始；0 表示不失败
    private final RuntimeException unexpected;
    int sends;

    RecordingSink(boolean failOnStart, int failOnSend, RuntimeException unexpected) {
      this.failOnStart = failOnStart;
      this.failOnSend = failOnSend;
      this.unexpected = unexpected;
    }

    static RecordingSink healthy() {
      return new RecordingSink(false, 0, null);
    }

    static RecordingSink failingOnStart() {
      return new RecordingSink(true, 0, null);
    }

    static RecordingSink failingOnSend(int n) {
      return new RecordingSink(false, n, null);
    }

    static RecordingSink throwingUnexpectedlyOnFirstSend() {
      return new RecordingSink(false, 0, new IllegalStateException("意外"));
    }

    @Override
    public void start() throws IOException {
      if (failOnStart) {
        throw new IOException("前端已断开");
      }
    }

    @Override
    public void send(String event, String payload) throws IOException {
      sends++;
      if (failOnSend == sends) {
        throw new IOException("前端已断开");
      }
      if (unexpected != null && sends == 1) {
        throw unexpected;
      }
      names.add(event);
      data.add(payload);
    }
  }

  @BeforeEach
  void setUp() {
    long aliceId = createUser("alice", PASSWORD, "MEMBER", true);
    long rootId = createUser("root", PASSWORD, "ADMIN", true);
    long kb =
        jdbc.queryForObject(
            "INSERT INTO knowledge_base (name, created_by) VALUES ('A', ?) RETURNING id",
            Long.class,
            rootId);
    jdbc.update(
        "INSERT INTO kb_member (kb_id, user_id, role) VALUES (?, ?, 'VIEWER')", kb, aliceId);
    alice = new AuthUser(aliceId, "alice", "ALICE", null, "MEMBER");
    conversation =
        jdbc.queryForObject(
            "INSERT INTO conversation (user_id, kb_ids) VALUES (?, ARRAY[?]::bigint[]) RETURNING id",
            Long.class,
            aliceId,
            kb);
  }

  private void stream(SseSink sink) {
    try (ChatSession session = chatService.prepare(alice, conversation, "怎么安装？")) {
      assertThatCode(() -> chatService.stream(session, sink)).doesNotThrowAnyException();
    }
  }

  private List<Map<String, Object>> assistants() {
    return jdbc.queryForList(
        "SELECT content, status, citations::text AS citations FROM message "
            + "WHERE conversation_id = ? AND role = 'assistant' ORDER BY id",
        conversation);
  }

  @Test
  void whenTheClientGoesAwayMidStreamPythonIsAbandonedAndWhatWasDeliveredIsKept() throws Exception {
    AI.handle(call -> {
      call.startEventStream();
      for (String text : List.of("A", "B", "C", "D")) {
        call.send(token(text));
        Thread.sleep(50);
      }
      call.pingUntilClosed(50);
    });

    stream(RecordingSink.failingOnSend(3)); // 第三个 token 发不出去

    assertThat(AI.awaitAborted(3000)).as("到 Python 的连接应当被关闭").isTrue();
    List<Map<String, Object>> assistants = assistants();
    assertThat(assistants).hasSize(1);
    // 只保存前端实际收到的两个 token；第三个收到了但没送达
    assertThat(assistants.get(0)).containsEntry("status", "ERROR").containsEntry("content", "AB");
    assertThat(assistants.get(0).get("citations")).isNull();
    assertThat(chatLock.tryAcquire(conversation)).as("锁已释放").isPresent();
  }

  @Test
  void whenTheResponseCannotEvenBeStartedNothingIsAskedOfPython() {
    AI.handle(call -> {
      call.startEventStream();
      call.finish();
    });

    stream(RecordingSink.failingOnStart());

    assertThat(AI.requests()).isEmpty();
    assertThat(assistants()).hasSize(1);
    assertThat(assistants().get(0)).containsEntry("status", "ERROR").containsEntry("content", "");
    assertThat(chatLock.tryAcquire(conversation)).isPresent();
  }

  @Test
  void ifTheClientLeavesJustBeforeDoneTheCompletedAnswerIsStillSavedAsOk() {
    AI.handle(call -> {
      call.startEventStream();
      call.sendAll(token("答"), citations(List.of()), done(1, 2, 3));
      call.finish();
    });

    stream(RecordingSink.failingOnSend(3)); // token、citations 送达，done 发不出去

    List<Map<String, Object>> assistants = assistants();
    // 回答是完整的，保存为 OK，不会再补一条 ERROR
    assertThat(assistants).hasSize(1);
    assertThat(assistants.get(0)).containsEntry("status", "OK").containsEntry("content", "答");
  }

  @Test
  void ifTheClientLeavesWhileTheErrorIsBeingSentTheFailedAnswerIsStillSavedOnce() {
    AI.handle(call -> call.respond(500, "text/plain", "boom"));

    stream(RecordingSink.failingOnSend(1)); // 连 error 事件都发不出去

    assertThat(assistants()).hasSize(1);
    assertThat(assistants().get(0)).containsEntry("status", "ERROR");
  }

  @Test
  void anUnexpectedExceptionWhileWritingIsContainedAndReportedAsAnInternalError() throws Exception {
    AI.handle(call -> {
      call.startEventStream();
      call.send(token("A"));
      call.pingUntilClosed(50);
    });
    RecordingSink sink = RecordingSink.throwingUnexpectedlyOnFirstSend();

    stream(sink);

    assertThat(sink.names).containsExactly("error");
    JsonNode error = json.readTree(sink.data.get(0));
    assertThat(error.path("code").asInt()).isEqualTo(50000);
    assertThat(error.path("message").asString()).isEqualTo("服务内部错误");
    assertThat(AI.awaitAborted(3000)).isTrue();
    assertThat(assistants()).hasSize(1);
    assertThat(assistants().get(0)).containsEntry("status", "ERROR");
    assertThat(chatLock.tryAcquire(conversation)).isPresent();
  }

  @Test
  void aHealthySinkReceivesTheEventsInOrder() {
    AI.handle(call -> {
      call.startEventStream();
      call.sendAll(token("答"), citations(List.of()), done(1, 2, 3));
      call.finish();
    });
    RecordingSink sink = RecordingSink.healthy();

    stream(sink);

    assertThat(sink.names).containsExactly("token", "citations", "done");
    assertThat(assistants()).hasSize(1);
  }
}
