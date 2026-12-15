package com.implmind.server.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

class AiPropertiesTest {

  private static final String TOKEN = "0123456789abcdef";
  private static final Duration THREE = Duration.ofSeconds(3);

  @ParameterizedTest
  @ValueSource(
      strings = {
        "http://localhost:8000",
        "http://localhost:8000/",
        "  http://localhost:8000  ",
        "https://ai.internal",
        "http://implmind-ai-api:8000",
        "http://[::1]:8000"
      })
  void acceptsPlainSchemeHostAndPort(String url) {
    AiProperties props = new AiProperties(url, TOKEN, THREE);

    assertThat(props.baseUrl()).doesNotEndWith("/").doesNotStartWith(" ");
    assertThat(props.endpoint("/internal/chat").getPath()).isEqualTo("/internal/chat");
  }

  @Test
  void buildsTheEndpointFromTheBase() {
    assertThat(new AiProperties("http://localhost:8000/", TOKEN, THREE).endpoint("/internal/chat"))
        .hasToString("http://localhost:8000/internal/chat");
  }

  @ParameterizedTest
  @NullAndEmptySource
  @ValueSource(
      strings = {
        "   ",
        "localhost:8000",
        "ftp://localhost:8000",
        "file:///etc/passwd",
        "http://",
        "http://user:pw@localhost:8000",
        "http://localhost:8000/api",
        "http://localhost:8000?x=1",
        "http://localhost:8000#frag",
        "http://local host:8000",
        // 带下划线的主机名不是合法的主机，URI 解析不出 host，HttpClient 也连不上
        "http://under_score:8000"
      })
  void rejectsAnythingElse(String url) {
    assertThatThrownBy(() -> new AiProperties(url, TOKEN, THREE))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("AI_BASE_URL");
  }

  @ParameterizedTest
  @NullAndEmptySource
  @ValueSource(strings = {"change_me", "0123456789abcde"})
  void rejectsAMissingOrShortToken(String token) {
    assertThatThrownBy(() -> new AiProperties("http://localhost:8000", token, THREE))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("INTERNAL_TOKEN");
  }

  @Test
  void aSixteenCharacterTokenIsEnough() {
    assertThat(new AiProperties("http://localhost:8000", "0123456789abcdef", THREE).internalToken())
        .hasSize(16);
  }

  @Test
  void theConnectTimeoutMustBePositive() {
    assertThatThrownBy(() -> new AiProperties("http://localhost:8000", TOKEN, Duration.ZERO))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(
            () -> new AiProperties("http://localhost:8000", TOKEN, Duration.ofSeconds(-1)))
        .isInstanceOf(IllegalArgumentException.class);
    assertThat(
            new AiProperties("http://localhost:8000", TOKEN, Duration.ofMillis(1)).connectTimeout())
        .isEqualTo(Duration.ofMillis(1));
  }

  @Test
  void theTokenNeverShowsUpInToString() {
    String text = new AiProperties("http://localhost:8000", TOKEN, THREE).toString();

    assertThat(text).doesNotContain(TOKEN).contains("***").contains("http://localhost:8000");
  }
}
