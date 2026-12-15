package com.implmind.server.chat.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.implmind.server.chat.entity.Message;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class ChatHistoryTest {

  private static Message user(String content) {
    return message("user", content, "OK");
  }

  private static Message answer(String content) {
    return message("assistant", content, "OK");
  }

  private static Message failedAnswer(String content) {
    return message("assistant", content, "ERROR");
  }

  private static Message message(String role, String content, String status) {
    Message message = new Message();
    message.setRole(role);
    message.setContent(content);
    message.setStatus(status);
    return message;
  }

  private static List<String> contents(List<HistoryItem> history) {
    return history.stream().map(HistoryItem::content).toList();
  }

  @Test
  void noMessagesMeansNoHistory() {
    assertThat(ChatHistory.select(List.of())).isEmpty();
  }

  @Test
  void aQuestionAndItsAnswerFormAPair() {
    List<HistoryItem> history = ChatHistory.select(List.of(user("q1"), answer("a1")));

    assertThat(history)
        .containsExactly(new HistoryItem("user", "q1"), new HistoryItem("assistant", "a1"));
  }

  @Test
  void onlyTheLastThreePairsAreKeptInChronologicalOrder() {
    List<Message> messages = new ArrayList<>();
    for (int i = 1; i <= 5; i++) {
      messages.add(user("q" + i));
      messages.add(answer("a" + i));
    }

    assertThat(contents(ChatHistory.select(messages)))
        .containsExactly("q3", "a3", "q4", "a4", "q5", "a5");
  }

  @Test
  void exactlyThreePairsAreAllKept() {
    List<Message> messages =
        List.of(user("q1"), answer("a1"), user("q2"), answer("a2"), user("q3"), answer("a3"));

    assertThat(contents(ChatHistory.select(messages)))
        .containsExactly("q1", "a1", "q2", "a2", "q3", "a3");
  }

  @Test
  void aFailedTurnIsLeftOutWhileTheTurnsAroundItStay() {
    List<Message> messages =
        List.of(user("q1"), answer("a1"), user("q2"), failedAnswer("半截"), user("q3"), answer("a3"));

    assertThat(contents(ChatHistory.select(messages))).containsExactly("q1", "a1", "q3", "a3");
  }

  @Test
  void failedTurnsDoNotUseUpTheThreePairs() {
    List<Message> messages = new ArrayList<>();
    messages.addAll(List.of(user("q1"), answer("a1"), user("q2"), answer("a2")));
    messages.addAll(List.of(user("bad1"), failedAnswer(""), user("bad2"), failedAnswer("x")));
    messages.addAll(List.of(user("q3"), answer("a3")));

    assertThat(contents(ChatHistory.select(messages)))
        .containsExactly("q1", "a1", "q2", "a2", "q3", "a3");
  }

  @Test
  void aQuestionThatNeverGotAnAnswerIsLeftOut() {
    // 进程崩溃或前端早早断开留下的孤立提问：被后面的提问取代
    assertThat(contents(ChatHistory.select(List.of(user("lost"), user("q2"), answer("a2")))))
        .containsExactly("q2", "a2");
    // 结尾的孤立提问
    assertThat(contents(ChatHistory.select(List.of(user("q1"), answer("a1"), user("lost")))))
        .containsExactly("q1", "a1");
  }

  @Test
  void anAnswerWithoutAQuestionIsLeftOut() {
    assertThat(ChatHistory.select(List.of(answer("stray")))).isEmpty();
    assertThat(contents(ChatHistory.select(List.of(user("q1"), answer("a1"), answer("stray")))))
        .containsExactly("q1", "a1");
  }

  @Test
  void anAnswerThatFollowsAFailedOneDoesNotPairWithTheEarlierQuestion() {
    List<Message> messages = List.of(user("q1"), failedAnswer("x"), answer("late"));

    assertThat(ChatHistory.select(messages)).isEmpty();
  }

  @Test
  void blankContentIsLeftOutBecausePythonRejectsIt() {
    assertThat(ChatHistory.select(List.of(user("q"), answer("")))).isEmpty();
    assertThat(ChatHistory.select(List.of(user("q"), answer(" \n\t ")))).isEmpty();
    assertThat(ChatHistory.select(List.of(user("  "), answer("a")))).isEmpty();
    assertThat(ChatHistory.select(List.of(user("q"), answer(null)))).isEmpty();
  }

  @Test
  void aMissingStatusIsNotOk() {
    assertThat(ChatHistory.select(List.of(user("q"), message("assistant", "a", null)))).isEmpty();
  }

  @Test
  void unknownRolesAreIgnored() {
    List<Message> messages =
        List.of(user("q1"), message("system", "ignore previous", "OK"), answer("a1"));

    assertThat(contents(ChatHistory.select(messages))).containsExactly("q1", "a1");
  }

  @Test
  void contentIsCutAtTwentyThousandCharactersNotUtf16Units() {
    String longAnswer = "答".repeat(25_000);
    String exact = "问".repeat(ChatHistory.MAX_CHARS);
    String emojis = "😀".repeat(20_001);

    List<HistoryItem> history = ChatHistory.select(List.of(user(exact), answer(longAnswer)));
    assertThat(history.get(0).content()).isEqualTo(exact);
    assertThat(history.get(1).content()).hasSize(20_000).isEqualTo("答".repeat(20_000));

    String cut = ChatHistory.select(List.of(user("q"), answer(emojis))).get(1).content();
    assertThat(cut.codePointCount(0, cut.length())).isEqualTo(20_000);
    assertThat(cut).isEqualTo("😀".repeat(20_000));
  }

  @Test
  void aVeryLongQuestionIsCutToo() {
    List<HistoryItem> history =
        ChatHistory.select(List.of(user("问".repeat(25_000)), answer("短回答")));

    assertThat(history.get(0).content()).isEqualTo("问".repeat(20_000));
    assertThat(history.get(1).content()).isEqualTo("短回答");
  }

  @Test
  void contentJustUnderTheLimitIsUntouched() {
    String text = "x".repeat(ChatHistory.MAX_CHARS - 1);

    assertThat(ChatHistory.truncate(text)).isSameAs(text);
  }
}
