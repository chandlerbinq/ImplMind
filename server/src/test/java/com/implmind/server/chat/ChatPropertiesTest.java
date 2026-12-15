package com.implmind.server.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ChatPropertiesTest {

  private static final Duration FIFTEEN = Duration.ofSeconds(15);
  private static final Duration SIXTY = Duration.ofSeconds(60);

  @ParameterizedTest
  @ValueSource(ints = {0, -1, 1001, 100000})
  void theRateLimitMustBeBetween1And1000(int limit) {
    assertThatThrownBy(() -> new ChatProperties(limit, FIFTEEN, SIXTY))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("CHAT_RATE_LIMIT_PER_MINUTE");
  }

  @Test
  void theRateLimitBoundsAreAccepted() {
    assertThat(new ChatProperties(1, FIFTEEN, SIXTY).rateLimitPerMinute()).isEqualTo(1);
    assertThat(new ChatProperties(1000, FIFTEEN, SIXTY).rateLimitPerMinute()).isEqualTo(1000);
  }

  @Test
  void theFirstTokenTimeoutMustBePositive() {
    assertThatThrownBy(() -> new ChatProperties(20, Duration.ZERO, SIXTY))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("CHAT_FIRST_TOKEN_TIMEOUT_SECONDS");
    assertThatThrownBy(() -> new ChatProperties(20, Duration.ofSeconds(-1), SIXTY))
        .isInstanceOf(IllegalArgumentException.class);
    assertThat(new ChatProperties(20, Duration.ofMillis(1), SIXTY).firstTokenTimeout())
        .isEqualTo(Duration.ofMillis(1));
  }

  @Test
  void theTotalTimeoutCannotBeShorterThanTheFirstTokenTimeoutOrLongerThanTenMinutes() {
    assertThatThrownBy(() -> new ChatProperties(20, FIFTEEN, Duration.ofSeconds(14)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("CHAT_TOTAL_TIMEOUT_SECONDS");
    assertThatThrownBy(() -> new ChatProperties(20, FIFTEEN, Duration.ofSeconds(601)))
        .isInstanceOf(IllegalArgumentException.class);
    // 边界：相等、正好十分钟
    assertThat(new ChatProperties(20, FIFTEEN, FIFTEEN).totalTimeout()).isEqualTo(FIFTEEN);
    assertThat(new ChatProperties(20, FIFTEEN, Duration.ofSeconds(600)).totalTimeout())
        .isEqualTo(Duration.ofMinutes(10));
  }
}
