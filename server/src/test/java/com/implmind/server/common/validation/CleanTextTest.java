package com.implmind.server.common.validation;

import static org.assertj.core.api.Assertions.assertThat;

import jakarta.validation.Validation;
import jakarta.validation.Validator;
import org.junit.jupiter.api.Test;

class CleanTextTest {

  private record Holder(@CleanText String text) {}

  private final Validator validator = Validation.buildDefaultValidatorFactory().getValidator();

  @Test
  void nullAndOrdinaryTextAreValid() {
    assertThat(validator.validate(new Holder(null))).isEmpty();
    assertThat(validator.validate(new Holder(""))).isEmpty();
    assertThat(validator.validate(new Holder("部署手册 v2\n第二行\t制表符 😀"))).isEmpty();
  }

  @Test
  void nulAndUnpairedSurrogatesAreInvalidWithAnExplanation() {
    for (String bad : new String[] {"a\u0000b", "\u0000", "a\ud800", "\udc00b"}) {
      var violations = validator.validate(new Holder(bad));
      assertThat(violations).as(bad).hasSize(1);
      assertThat(violations.iterator().next().getMessage()).isEqualTo("不能包含 NUL 等非法字符");
    }
  }
}
