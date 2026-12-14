package com.implmind.server.security;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class PasswordPolicyTest {

  @ParameterizedTest
  @CsvSource({"7,false", "8,true", "72,true", "73,false"})
  void lengthIsMeasuredInBytes(int length, boolean valid) {
    assertThat(PasswordPolicy.isValid("a".repeat(length))).isEqualTo(valid);
  }

  @ParameterizedTest
  @CsvSource({"2,false", "3,true", "24,true", "25,false"})
  void chineseCharactersCountAsThreeBytesEach(int characters, boolean valid) {
    assertThat(PasswordPolicy.isValid("密".repeat(characters))).isEqualTo(valid);
  }

  @org.junit.jupiter.api.Test
  void nullIsInvalid() {
    assertThat(PasswordPolicy.isValid(null)).isFalse();
  }

  @ParameterizedTest
  @CsvSource({"72,false", "73,true"})
  void theBcryptLimitIsExceededOnlyAbove72Bytes(int length, boolean exceeds) {
    assertThat(PasswordPolicy.exceedsBcryptLimit("a".repeat(length))).isEqualTo(exceeds);
  }
}
