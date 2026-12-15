package com.implmind.server.user;

import java.util.regex.Pattern;

/** 用户名规则（ADR 0010）：创建用户的接口和初始管理员共用，不会各写各的。 */
public final class UserRules {

  /** 1–64 个字符，只允许字母、数字和 {@code _ . @ -}，区分大小写。 */
  public static final String USERNAME_REGEX = "[A-Za-z0-9_.@-]{1,64}";

  public static final String USERNAME_MESSAGE = "只能包含字母、数字和 _ . @ -，1–64 个字符";

  private static final Pattern USERNAME = Pattern.compile(USERNAME_REGEX);

  private UserRules() {}

  public static boolean isValidUsername(String username) {
    return username != null && USERNAME.matcher(username).matches();
  }
}
