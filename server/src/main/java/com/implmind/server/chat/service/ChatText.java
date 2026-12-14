package com.implmind.server.chat.service;

/** 会话标题、提问、回答的文本处理。用户提交的文本不可信：写进 PostgreSQL 之前要去掉它不能存的字符。 */
public final class ChatText {

  /** 第一次提问生成标题时保留的字数（ARCHITECTURE.md 7.3）。 */
  public static final int AUTO_TITLE_CHARS = 30;

  private ChatText() {}

  /**
   * 把文本整理成单行：控制字符、格式字符（如从右到左覆盖符）、不成对的代理项直接去掉，各种空白折叠成一个空格，去掉首尾空白，最多保留 {@code maxCodePoints} 个字符（按
   * Unicode 码点，不会把一个 emoji 劈成两半）。结果为空时返回 null。
   */
  public static String singleLine(String raw, int maxCodePoints) {
    if (raw == null) {
      return null;
    }
    StringBuilder out = new StringBuilder();
    boolean pendingSpace = false;
    int count = 0;
    for (int i = 0; i < raw.length(); ) {
      int cp = raw.codePointAt(i);
      i += Character.charCount(cp);
      if (Character.isWhitespace(cp) || Character.isSpaceChar(cp)) {
        pendingSpace = true;
      } else if (Character.isISOControl(cp)
          || Character.getType(cp) == Character.FORMAT
          || (cp >= Character.MIN_SURROGATE && cp <= Character.MAX_SURROGATE)) {
        // 直接丢弃，不当作分隔符：它们在显示上是不可见的
      } else {
        // 空格和它后面的字符要么一起放进去，要么都不放：结果不能以空格结尾
        boolean withSpace = pendingSpace && !out.isEmpty();
        int needed = withSpace ? 2 : 1;
        if (count + needed > maxCodePoints) {
          break;
        }
        if (withSpace) {
          out.append(' ');
        }
        out.appendCodePoint(cp);
        count += needed;
        pendingSpace = false;
      }
    }
    return out.isEmpty() ? null : out.toString();
  }

  /** 提问里有 PostgreSQL 的文本类型存不了的 NUL，或者不成对的代理项（编码成 UTF-8 时会出错）。 */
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
