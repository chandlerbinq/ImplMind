package com.implmind.server.common.db;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

class AiRolePropertiesTest {

  @ParameterizedTest
  @NullAndEmptySource
  @ValueSource(strings = {"change_me", "0123456789abcde"})
  void aMissingOrShortPasswordIsRefusedAtStartup(String password) {
    assertThatThrownBy(() -> new AiRoleProperties(password))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("AI_DB_PASSWORD");
  }

  @Test
  void sixteenCharactersAreEnough() {
    assertThat(new AiRoleProperties("0123456789abcdef").password()).hasSize(16);
  }

  @Test
  void aPasswordWithNulIsRefusedBecausePostgresCannotStoreIt() {
    assertThatThrownBy(() -> new AiRoleProperties("0123456789abcdef" + (char) 0))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("AI_DB_PASSWORD");
  }

  @Test
  void theRoleNameIsFixed() {
    assertThat(AiRoleProperties.ROLE).isEqualTo("implmind_ai");
  }

  @Test
  void thePasswordNeverShowsUpInToString() {
    String text = new AiRoleProperties("super-secret-value-0123456789").toString();

    assertThat(text).doesNotContain("super-secret").contains("***");
  }
}
