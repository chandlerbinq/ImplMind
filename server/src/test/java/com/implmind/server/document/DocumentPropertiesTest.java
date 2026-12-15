package com.implmind.server.document;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

class DocumentPropertiesTest {

  @ParameterizedTest
  @ValueSource(ints = {0, -1, 51, 1000})
  void theUploadLimitMustBeBetween1And50(int mb) {
    assertThatThrownBy(() -> new UploadProperties(Path.of("/x"), mb))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("UPLOAD_MAX_SIZE_MB");
  }

  @Test
  void theUploadLimitBoundsAreAccepted() {
    assertThat(new UploadProperties(Path.of("/x"), 1).maxBytes()).isEqualTo(1024 * 1024);
    assertThat(new UploadProperties(Path.of("/x"), 50).maxBytes()).isEqualTo(50L * 1024 * 1024);
  }

  @Test
  void theUploadDirectoryIsRequired() {
    assertThatThrownBy(() -> new UploadProperties(null, 50))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("UPLOAD_DIR");
  }

  @Test
  void ingestSettingsMustBeUsable() {
    Duration five = Duration.ofMinutes(5);
    Duration one = Duration.ofMinutes(1);
    Duration thirty = Duration.ofMinutes(30);
    for (String stream : new String[] {null, "", "  "}) {
      assertThatThrownBy(() -> new IngestProperties(stream, 10, five, one, 100, thirty))
          .isInstanceOf(IllegalArgumentException.class);
    }
    assertThatThrownBy(() -> new IngestProperties("s", 0, five, one, 100, thirty))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new IngestProperties("s", 10, five, one, 0, thirty))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new IngestProperties("s", 10, Duration.ZERO, one, 100, thirty))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(
            () -> new IngestProperties("s", 10, five, Duration.ofSeconds(-1), 100, thirty))
        .isInstanceOf(IllegalArgumentException.class);
    for (Duration bad : new Duration[] {Duration.ZERO, Duration.ofSeconds(-1)}) {
      assertThatThrownBy(() -> new IngestProperties("s", 10, five, one, 100, bad))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("重投");
    }
    assertThat(new IngestProperties("s", 10, five, one, 100, Duration.ofMillis(1)).republishAfter())
        .isEqualTo(Duration.ofMillis(1));
    // 补偿的最小等待时间可以为 0（测试里用），其余边界值合法
    assertThat(
            new IngestProperties("s", 1, Duration.ofMillis(1), Duration.ZERO, 1, thirty).stream())
        .isEqualTo("s");
  }

  @Test
  void ingestDefaultsAreTheDocumentedOnes() {
    // 只给一项，其余走 @DefaultValue。运维没配置时生效的就是这些值（ADR 0012、ADR 0016 I5）
    IngestProperties defaults =
        new Binder(new MapConfigurationPropertySource(Map.of("implmind.ingest.stream", "s")))
            .bind("implmind.ingest", IngestProperties.class)
            .get();

    assertThat(defaults.streamMaxLen()).isEqualTo(10_000);
    assertThat(defaults.compensationInterval()).isEqualTo(Duration.ofMinutes(5));
    assertThat(defaults.compensationMinAge()).isEqualTo(Duration.ofMinutes(1));
    assertThat(defaults.compensationBatch()).isEqualTo(100);
    assertThat(defaults.republishAfter()).isEqualTo(Duration.ofMinutes(30));
  }
}
