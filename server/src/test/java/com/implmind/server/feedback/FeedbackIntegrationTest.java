package com.implmind.server.feedback;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.implmind.server.ApiTestSupport;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.web.servlet.MvcResult;

/** 对回答点赞、点踩（ADR 0013）。 */
class FeedbackIntegrationTest extends ApiTestSupport {

  private long aliceId;
  private long conversation;
  private long answer;
  private String admin;
  private String alice;
  private String bob;

  @BeforeEach
  void setUp() throws Exception {
    long rootId = createUser("root", PASSWORD, "ADMIN", true);
    aliceId = createUser("alice", PASSWORD, "MEMBER", true);
    createUser("bob", PASSWORD, "MEMBER", true);
    long kb =
        jdbc.queryForObject(
            "INSERT INTO knowledge_base (name, created_by) VALUES ('A', ?) RETURNING id",
            Long.class,
            rootId);
    conversation = newConversation(aliceId, kb);
    addMessage(conversation, "user", "怎么装？", "OK");
    answer = addMessage(conversation, "assistant", "先下载", "OK");
    admin = accessTokenOf("root", PASSWORD);
    alice = accessTokenOf("alice", PASSWORD);
    bob = accessTokenOf("bob", PASSWORD);
  }

  // ------------------------------------------------------------------ 辅助

  private long newConversation(long userId, long kb) {
    return jdbc.queryForObject(
        "INSERT INTO conversation (user_id, kb_ids) VALUES (?, ARRAY[?]::bigint[]) RETURNING id",
        Long.class,
        userId,
        kb);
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

  private MvcResult feedback(String token, long messageId, Object body) throws Exception {
    return send(post("/api/v1/messages/" + messageId + "/feedback"), token, body);
  }

  private List<Map<String, Object>> stored() {
    return jdbc.queryForList(
        "SELECT message_id, user_id, rating, comment, handled FROM feedback ORDER BY id");
  }

  // ------------------------------------------------------------------ 提交

  @Test
  void aThumbsUpIsSavedAndEchoed() throws Exception {
    MvcResult result = feedback(alice, answer, Map.of("rating", 1));

    assertThat(result.getResponse().getStatus()).isEqualTo(200);
    assertThat(read(result, "$.data.messageId")).isEqualTo(Long.toString(answer));
    assertThat(read(result, "$.data.rating")).isEqualTo("1");
    assertThat(read(result, "$.data.comment")).isEqualTo("null");
    assertThat(stored()).hasSize(1);
    assertThat(stored().get(0))
        .containsEntry("message_id", answer)
        .containsEntry("user_id", aliceId)
        .containsEntry("rating", 1)
        .containsEntry("handled", false);
    assertThat(stored().get(0).get("comment")).isNull();
  }

  @Test
  void aThumbsDownCarriesItsComment() throws Exception {
    MvcResult result = feedback(alice, answer, Map.of("rating", -1, "comment", "步骤不对\n第二步缺失"));

    assertThat(read(result, "$.data.rating")).isEqualTo("-1");
    assertThat(read(result, "$.data.comment")).isEqualTo("步骤不对\n第二步缺失");
    assertThat(stored().get(0)).containsEntry("rating", -1);
  }

  @Test
  void submittingAgainUpdatesTheSameFeedbackAndLeavesHandledAlone() throws Exception {
    feedback(alice, answer, Map.of("rating", -1, "comment", "不对"));
    jdbc.update("UPDATE feedback SET handled = true");

    MvcResult second = feedback(alice, answer, Map.of("rating", 1));

    assertThat(second.getResponse().getStatus()).isEqualTo(200);
    assertThat(read(second, "$.data.rating")).isEqualTo("1");
    assertThat(read(second, "$.data.comment")).isEqualTo("null");
    assertThat(stored()).hasSize(1);
    assertThat(stored().get(0))
        .containsEntry("rating", 1)
        .containsEntry("handled", true)
        .containsEntry("user_id", aliceId);
    assertThat(stored().get(0).get("comment")).isNull();
  }

  @Test
  void theCommentIsTrimmedAndABlankOneMeansNoComment() throws Exception {
    assertThat(
            read(
                feedback(alice, answer, Map.of("rating", 1, "comment", "  很好  ")),
                "$.data.comment"))
        .isEqualTo("很好");
    assertThat(
            read(feedback(alice, answer, Map.of("rating", 1, "comment", " \n ")), "$.data.comment"))
        .isEqualTo("null");
    assertThat(stored().get(0).get("comment")).isNull();
  }

  @Test
  void aCommentOfExactly1000CharactersIsAcceptedAndOneMoreIsNot() throws Exception {
    assertThat(
            feedback(alice, answer, Map.of("rating", 1, "comment", "好".repeat(1000)))
                .getResponse()
                .getStatus())
        .isEqualTo(200);
    assertError(
        feedback(alice, answer, Map.of("rating", 1, "comment", "好".repeat(1001))), 400, 40001);
  }

  @Test
  void aCommentWithCharactersThatCannotBeStoredIsRefused() throws Exception {
    assertError(feedback(alice, answer, "{\"rating\":1,\"comment\":\"a\\u0000b\"}"), 400, 40001);
    assertError(feedback(alice, answer, "{\"rating\":1,\"comment\":\"a\\ud800\"}"), 400, 40001);
    assertThat(stored()).isEmpty();
  }

  @ParameterizedTest
  @ValueSource(strings = {"0", "2", "-2", "100", "null", "\"abc\"", "[]"})
  void theRatingMustBeOneOrMinusOne(String rating) throws Exception {
    assertError(feedback(alice, answer, "{\"rating\":" + rating + "}"), 400, 40001);
    assertThat(stored()).isEmpty();
  }

  @Test
  void theRatingIsRequired() throws Exception {
    assertError(feedback(alice, answer, "{}"), 400, 40001);
    assertError(feedback(alice, answer, "{\"comment\":\"x\"}"), 400, 40001);
    assertError(feedback(alice, answer, "not json"), 400, 40001);
    assertThat(stored()).isEmpty();
  }

  // ------------------------------------------------------------------ 对象

  @Test
  void onlyAnAnswerThatCompletedCanBeRated() throws Exception {
    long question = addMessage(conversation, "user", "又一个问题", "OK");
    long failed = addMessage(conversation, "assistant", "半截", "ERROR");

    assertError(feedback(alice, question, Map.of("rating", 1)), 400, 40001);
    assertError(feedback(alice, failed, Map.of("rating", 1)), 400, 40001);
    assertThat(stored()).isEmpty();
  }

  @Test
  void otherPeoplesMessagesAreNotFoundEvenForAnAdmin() throws Exception {
    assertError(feedback(bob, answer, Map.of("rating", 1)), 404, 40400);
    assertError(feedback(admin, answer, Map.of("rating", 1)), 404, 40400);
    assertThat(stored()).isEmpty();
  }

  @Test
  void aMissingMessageIsNotFound() throws Exception {
    assertError(feedback(alice, 999999, Map.of("rating", 1)), 404, 40400);
  }

  @Test
  void aMessageInADeletedConversationIsNotFound() throws Exception {
    MvcResult deleted = send(delete("/api/v1/conversations/" + conversation), alice, null);
    assertThat(deleted.getResponse().getStatus()).isEqualTo(200);

    assertError(feedback(alice, answer, Map.of("rating", 1)), 404, 40400);
    assertThat(stored()).isEmpty();
  }

  @Test
  void ratingRequiresLogin() throws Exception {
    assertError(feedback(null, answer, Map.of("rating", 1)), 401, 40101);
  }

  @Test
  void aNonNumericMessageIdIsAValidationError() throws Exception {
    MvcResult result = send(post("/api/v1/messages/abc/feedback"), alice, Map.of("rating", 1));

    assertThat(result.getResponse().getStatus()).isEqualTo(400);
  }

  @Test
  void concurrentSubmissionsForTheSameMessageEndUpAsOneFeedback() throws Exception {
    List<Callable<Integer>> tasks = new ArrayList<>();
    for (int i = 0; i < 12; i++) {
      int rating = i % 2 == 0 ? 1 : -1;
      tasks.add(() -> feedback(alice, answer, Map.of("rating", rating)).getResponse().getStatus());
    }

    try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
      for (Future<Integer> status : executor.invokeAll(tasks)) {
        assertThat(status.get()).isEqualTo(200);
      }
    }

    assertThat(stored()).hasSize(1);
  }
}
