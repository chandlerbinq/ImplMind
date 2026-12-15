package com.implmind.server.document.dto;

import com.implmind.server.document.mapper.ChunkRow;

public record ChunkView(
    String id, int chunkIndex, String content, String headingPath, Integer pageNo, int charCount) {

  public static ChunkView of(ChunkRow row) {
    return new ChunkView(
        Long.toString(row.id),
        row.chunkIndex,
        row.content,
        row.headingPath,
        row.pageNo,
        row.charCount);
  }
}
