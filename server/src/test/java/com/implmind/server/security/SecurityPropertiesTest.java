package com.implmind.server.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

/** 配置自检：弱密钥不能启动（ADR 0009）。 */
class SecurityPropertiesTest {

  private static SecurityProperties withSecret(String secret) {
    return new SecurityProperties(secret, 30, 7, "admin", "", 5, 15);
  }

  @ParameterizedTest
  @NullSource
  @ValueSource(strings = {"", "short", "change_me", "change_me_change_me_change_me_change_me"})
  void aMissingShortOrExampleSecretIsRejected(String secret) {
    assertThatThrownBy(() -> withSecret(secret))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("JWT_SECRET");
  }

  @Test
  void theSecretMustBeAtLeast32BytesNotCharacters() {
    assertThatThrownBy(() -> withSecret("x".repeat(31)))
        .isInstanceOf(IllegalArgumentException.class);
    assertThat(withSecret("x".repeat(32)).jwtSecret()).hasSize(32);
    // 11 个汉字是 33 字节（UTF-8），按字节算够长；按字符算只有 11
    assertThat(withSecret("密".repeat(11)).jwtSecret()).hasSize(11);
  }

  @ParameterizedTest
  @ValueSource(ints = {0, -1})
  void lifetimesAndLimitsMustBePositive(int value) {
    String secret = "x".repeat(32);
    assertThatThrownBy(() -> new SecurityProperties(secret, value, 7, "a", "", 5, 15))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new SecurityProperties(secret, 30, value, "a", "", 5, 15))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new SecurityProperties(secret, 30, 7, "a", "", value, 15))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new SecurityProperties(secret, 30, 7, "a", "", 5, value))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void toStringNeverContainsTheSecretOrThePassword() {
    var props =
        new SecurityProperties(
            "super-secret-value-0123456789abcdef", 30, 7, "admin", "hunter2hunter2", 5, 15);
    assertThat(props.toString()).doesNotContain("super-secret-value").doesNotContain("hunter2");
  }
}
