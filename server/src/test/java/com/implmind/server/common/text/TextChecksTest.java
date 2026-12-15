package com.implmind.server.common.text;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class TextChecksTest {

  // ---------------------------------------------------------------- hasIllegalChars

  @Test
  void ordinaryTextIsLegal() {
    assertThat(TextChecks.hasIllegalChars("")).isFalse();
    assertThat(TextChecks.hasIllegalChars("如何安装 ERP？\n第二行\t制表符")).isFalse();
    assertThat(TextChecks.hasIllegalChars("成对的 😀 emoji")).isFalse();
  }

  @Test
  void nulIsIllegal() {
    assertThat(TextChecks.hasIllegalChars("a\u0000b")).isTrue();
    assertThat(TextChecks.hasIllegalChars("\u0000")).isTrue();
  }

  @Test
  void unpairedSurrogatesAreIllegal() {
    assertThat(TextChecks.hasIllegalChars("a\ud800")).isTrue(); // 末尾的高位代理项
    assertThat(TextChecks.hasIllegalChars("a\ud800b")).isTrue(); // 高位后面不是低位
    assertThat(TextChecks.hasIllegalChars("a\udc00b")).isTrue(); // 单独的低位
    assertThat(TextChecks.hasIllegalChars("\udc00\ud800")).isTrue(); // 顺序反了
    assertThat(TextChecks.hasIllegalChars("\ud800\ud800\udc00")).isTrue(); // 前一个高位落单
  }

  // ---------------------------------------------------------------- stripNul

  @Test
  void stripNulRemovesOnlyNul() {
    assertThat(TextChecks.stripNul("a\u0000b\u0000")).isEqualTo("ab");
    assertThat(TextChecks.stripNul("正常文本\n")).isEqualTo("正常文本\n");
    assertThat(TextChecks.stripNul("")).isEmpty();
  }
}
