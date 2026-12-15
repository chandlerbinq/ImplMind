package com.implmind.server.common.text;

/**
 * 用户提交的文本在写进 PostgreSQL 之前的检查。{@code text} 和 {@code jsonb} 都不能含 {@code NUL}（{@code \u0000}）：
 * 查询参数或写入里一出现它，驱动就报 22021，不处理会变成 500（ADR 0016 S3）。不成对的代理项编码成 UTF-8 时也会出错。
 */
public final class TextChecks {

  private TextChecks() {}

  /** 含有 PostgreSQL 的文本类型存不了的 NUL，或者不成对的代理项。 */
  public static boolean hasIllegalChars(String text) {
    for (int i = 0; i < text.length(); i++) {
      char c = text.charAt(i);
      if (c == '\u0000') {
        return true;
      }
      if (Character.isHighSurrogate(c)) {
        if (i + 1 >= text.length() || !Character.isLowSurrogate(text.charAt(i + 1))) {
          return true;
        }
        i++;
      } else if (Character.isLowSurrogate(c)) {
        return true;
      }
    }
    return false;
  }

  /** 去掉 NUL（模型输出里理论上不会有，但 PostgreSQL 遇到它会整条写入失败）。 */
  public static String stripNul(String text) {
    return text.indexOf('\u0000') < 0 ? text : text.replace("\u0000", "");
  }
}
