package com.implmind.server.chat.service;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class ChatTextTest {

  // ---------------------------------------------------------------- singleLine

  @Test
  void nullAndBlankBecomeNull() {
    assertThat(ChatText.singleLine(null, 30)).isNull();
    assertThat(ChatText.singleLine("", 30)).isNull();
    assertThat(ChatText.singleLine(" \n\t\u00a0\u3000 ", 30)).isNull();
  }

  @Test
  void collapsesEveryKindOfWhitespaceIntoOneSpace() {
    assertThat(ChatText.singleLine("  如何\n\n  安装\t部署\r\n 手册  ", 30)).isEqualTo("如何 安装 部署 手册");
    // 不换行空格、全角空格也是空白
    assertThat(ChatText.singleLine("a\u00a0b\u3000c", 30)).isEqualTo("a b c");
  }

  @Test
  void dropsControlAndFormatCharactersWithoutSplittingTheWord() {
    // NUL、响铃、从右到左覆盖符、零宽空格：不可见，直接去掉，前后的字符连在一起
    assertThat(ChatText.singleLine("a\u0000b\u0007c\u202ed\u200be", 30)).isEqualTo("abcde");
  }

  @Test
  void dropsUnpairedSurrogatesButKeepsEmoji() {
    assertThat(ChatText.singleLine("a\ud800b\udc00c", 30)).isEqualTo("abc");
    assertThat(ChatText.singleLine("a😀b", 30)).isEqualTo("a😀b");
  }

  @Test
  void truncatesByCodePointsNotUtf16Units() {
    String emojis = "😀".repeat(40);
    String result = ChatText.singleLine(emojis, 30);
    assertThat(result.codePointCount(0, result.length())).isEqualTo(30);
    assertThat(result).isEqualTo("😀".repeat(30));
  }

  @Test
  void keepsExactlyTheLimitAndCutsOneMore() {
    assertThat(ChatText.singleLine("a".repeat(30), 30)).isEqualTo("a".repeat(30));
    assertThat(ChatText.singleLine("a".repeat(31), 30)).isEqualTo("a".repeat(30));
    assertThat(ChatText.singleLine("a".repeat(200), 200)).hasSize(200);
  }

  @Test
  void neverEndsWithASpaceWhenTheLimitFallsOnIt() {
    // 空格和后面的字符一起算：放不下就都不放
    assertThat(ChatText.singleLine("ab cd", 3)).isEqualTo("ab");
    assertThat(ChatText.singleLine("ab cd", 4)).isEqualTo("ab c");
    assertThat(ChatText.singleLine("ab cd", 5)).isEqualTo("ab cd");
    assertThat(ChatText.singleLine("ab     ", 30)).isEqualTo("ab");
  }

  @Test
  void leadingWhitespaceDoesNotCountOrProduceASpace() {
    assertThat(ChatText.singleLine("     ab", 2)).isEqualTo("ab");
  }

  // ---------------------------------------------------------------- hasIllegalChars

  @Test
  void ordinaryTextIsLegal() {
    assertThat(ChatText.hasIllegalChars("")).isFalse();
    assertThat(ChatText.hasIllegalChars("如何安装 ERP？\n第二行\t制表符")).isFalse();
    assertThat(ChatText.hasIllegalChars("成对的 😀 emoji")).isFalse();
  }

  @Test
  void nulIsIllegal() {
    assertThat(ChatText.hasIllegalChars("a\u0000b")).isTrue();
    assertThat(ChatText.hasIllegalChars("\u0000")).isTrue();
  }

  @Test
  void unpairedSurrogatesAreIllegal() {
    assertThat(ChatText.hasIllegalChars("a\ud800")).isTrue(); // 末尾的高位代理项
    assertThat(ChatText.hasIllegalChars("a\ud800b")).isTrue(); // 高位后面不是低位
    assertThat(ChatText.hasIllegalChars("a\udc00b")).isTrue(); // 单独的低位
    assertThat(ChatText.hasIllegalChars("\udc00\ud800")).isTrue(); // 顺序反了
    assertThat(ChatText.hasIllegalChars("\ud800\ud800\udc00")).isTrue(); // 前一个高位落单
  }

  // ---------------------------------------------------------------- stripNul

  @Test
  void stripNulRemovesOnlyNul() {
    assertThat(ChatText.stripNul("a\u0000b\u0000")).isEqualTo("ab");
    assertThat(ChatText.stripNul("正常文本\n")).isEqualTo("正常文本\n");
    assertThat(ChatText.stripNul("")).isEmpty();
  }
}
