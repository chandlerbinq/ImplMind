package com.implmind.server.document.mapper;

/** 切片列表的一行：不含向量和分词，它们很大，调试用不到。 */
public class ChunkRow {
  public Long id;
  public Integer chunkIndex;
  public String content;
  public String headingPath;
  public Integer pageNo;
  public Integer charCount;
}
