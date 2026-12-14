package com.implmind.server.document.dto;

import com.implmind.server.document.entity.Document;
import java.time.OffsetDateTime;

/** 文档的对外视图：不含存储路径和哈希（内部信息）。ID 以字符串返回。 */
public record DocumentView(
    String id,
    String kbId,
    String fileName,
    String fileType,
    long fileSize,
    String status,
    int chunkCount,
    String errorMsg,
    String uploadedBy,
    OffsetDateTime createdAt,
    OffsetDateTime updatedAt) {

  public static DocumentView of(Document d) {
    return new DocumentView(
        Long.toString(d.getId()),
        Long.toString(d.getKbId()),
        d.getFileName(),
        d.getFileType(),
        d.getFileSize(),
        d.getStatus(),
        d.getChunkCount() == null ? 0 : d.getChunkCount(),
        d.getErrorMsg(),
        Long.toString(d.getUploadedBy()),
        d.getCreatedAt(),
        d.getUpdatedAt());
  }
}
