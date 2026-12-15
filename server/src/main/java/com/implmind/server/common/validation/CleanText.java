package com.implmind.server.common.validation;

import jakarta.validation.Constraint;
import jakarta.validation.Payload;
import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 文本里不能有 {@code NUL} 和不成对的代理项（PostgreSQL 存不了，会变成 500）。{@code null} 是合法的，是否必填由别的约束管。
 * 换行、制表符等正常字符不受影响。
 */
@Documented
@Constraint(validatedBy = CleanTextValidator.class)
@Target({ElementType.FIELD, ElementType.PARAMETER, ElementType.RECORD_COMPONENT})
@Retention(RetentionPolicy.RUNTIME)
public @interface CleanText {

  String message() default "不能包含 NUL 等非法字符";

  Class<?>[] groups() default {};

  Class<? extends Payload>[] payload() default {};
}
