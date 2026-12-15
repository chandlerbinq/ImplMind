package com.implmind.server.document;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/** 入库任务的投递和补偿（ADR 0012）。 */
@ConfigurationProperties(prefix = "implmind.ingest")
public record IngestProperties(
    @DefaultValue("implmind:ingest") String stream,
    @DefaultValue("10000") long streamMaxLen,
    @DefaultValue("5m") Duration compensationInterval,
    @DefaultValue("1m") Duration compensationMinAge,
    @DefaultValue("100") int compensationBatch,
    @DefaultValue("30m") Duration republishAfter) {

  public IngestProperties {
    if (stream == null || stream.isBlank()) {
      throw new IllegalArgumentException("INGEST_STREAM 不能为空");
    }
    if (streamMaxLen < 1
        || compensationBatch < 1
        || compensationInterval.isNegative()
        || compensationInterval.isZero()
        || compensationMinAge.isNegative()) {
      throw new IllegalArgumentException("Stream 长度、补偿间隔和批量大小必须为正");
    }
    if (republishAfter.isNegative() || republishAfter.isZero()) {
      throw new IllegalArgumentException("重投已投递任务的等待时间必须为正");
    }
  }
}
