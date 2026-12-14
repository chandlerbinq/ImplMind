package com.implmind.server.kb.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.implmind.server.kb.KbRole;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** 缓存内容的格式：不依赖 Redis。 */
class KbAccessCacheTest {

  @Test
  void theFormatRoundTripsAndKeepsTheOrder() {
    Map<Long, KbRole> roles = new LinkedHashMap<>();
    roles.put(25L, KbRole.VIEWER);
    roles.put(1L, KbRole.MANAGER);

    assertThat(KbAccessCache.format(roles)).isEqualTo("25=VIEWER,1=MANAGER");
    assertThat(KbAccessCache.parse("25=VIEWER,1=MANAGER")).isEqualTo(roles);
  }

  @Test
  void anEmptySetIsTheEmptyString() {
    assertThat(KbAccessCache.format(Map.of())).isEmpty();
    assertThat(KbAccessCache.parse("")).isEmpty();
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "garbage",
        "1=",
        "=VIEWER",
        "1=OWNER",
        "x=VIEWER",
        "1=VIEWER,",
        ",1=VIEWER",
        "1:VIEWER"
      })
  void corruptContentIsRejected(String value) {
    assertThatThrownBy(() -> KbAccessCache.parse(value))
        .isInstanceOf(IllegalArgumentException.class);
  }
}
