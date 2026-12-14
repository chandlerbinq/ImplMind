package com.implmind.server.security;

import java.nio.charset.StandardCharsets;

/** 密码规则（ADR 0009）：8–72 字节。BCrypt 只取前 72 字节，超出的部分会被静默忽略，所以拒绝。 */
public final class PasswordPolicy {

  public static final int MIN_BYTES = 8;
  public static final int MAX_BYTES = 72;
  public static final String DESCRIPTION = "密码长度必须在 8 到 72 个字节之间";

  private PasswordPolicy() {}

  public static boolean isValid(String password) {
    if (password == null) {
      return false;
    }
    int bytes = password.getBytes(StandardCharsets.UTF_8).length;
    return bytes >= MIN_BYTES && bytes <= MAX_BYTES;
  }

  /** 超过 72 字节的输入不可能是合法密码，也不能交给 BCrypt 比较（只比较前 72 字节）。 */
  public static boolean exceedsBcryptLimit(String password) {
    return password.getBytes(StandardCharsets.UTF_8).length > MAX_BYTES;
  }
}
