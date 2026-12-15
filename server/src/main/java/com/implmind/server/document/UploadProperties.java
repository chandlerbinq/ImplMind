package com.implmind.server.document;

import java.nio.file.Path;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 上传文件的存放目录和大小上限（.env.example 的 UPLOAD_DIR、UPLOAD_MAX_SIZE_MB）。
 *
 * <p>上限不能超过 50：Spring 的 max-file-size（50MB）和 Nginx 的 client_max_body_size 是同一个值，
 * 三处要一致（ARCHITECTURE.md 7.1）。
 */
@ConfigurationProperties(prefix = "implmind.upload")
public record UploadProperties(Path dir, int maxSizeMb) {

  public static final int HARD_LIMIT_MB = 50;

  public UploadProperties {
    if (dir == null) {
      throw new IllegalArgumentException("UPLOAD_DIR 必须设置");
    }
    if (maxSizeMb < 1 || maxSizeMb > HARD_LIMIT_MB) {
      throw new IllegalArgumentException(
          "UPLOAD_MAX_SIZE_MB 必须在 1 到 " + HARD_LIMIT_MB + " 之间（Spring 和 Nginx 的上限也是 50MB）");
    }
  }

  public long maxBytes() {
    return maxSizeMb * 1024L * 1024L;
  }
}
