package com.implmind.server.common.validation;

import com.implmind.server.common.text.TextChecks;
import jakarta.validation.ConstraintValidator;
import jakarta.validation.ConstraintValidatorContext;

public class CleanTextValidator implements ConstraintValidator<CleanText, CharSequence> {

  @Override
  public boolean isValid(CharSequence value, ConstraintValidatorContext context) {
    return value == null || !TextChecks.hasIllegalChars(value.toString());
  }
}
