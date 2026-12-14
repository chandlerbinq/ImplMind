package com.implmind.server.document.mapper;

import com.baomidou.mybatisplus.core.metadata.IPage;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

/** Java 只读 {@code chunk} 表；写入只由 Python 的 Worker 做（.kiro/steering/tech.md）。 */
@Mapper
public interface ChunkMapper {

  @Select(
      "SELECT id, chunk_index AS chunkIndex, content, heading_path AS headingPath, "
          + "page_no AS pageNo, char_count AS charCount "
          + "FROM chunk WHERE doc_id = #{docId} ORDER BY chunk_index")
  IPage<ChunkRow> pageByDoc(IPage<ChunkRow> page, @Param("docId") long docId);
}
