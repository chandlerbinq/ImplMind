package com.implmind.server.document.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.implmind.server.document.entity.Document;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

/**
 * 状态更新都带 {@code WHERE status = 原状态}（ARCHITECTURE.md 5.7）：影响行数为 0 就说明状态已经变了。 自定义的 SQL 不会被
 * MyBatis-Plus 自动加上软删除条件，所以这里显式写 {@code deleted = false}。
 */
@Mapper
public interface DocumentMapper extends BaseMapper<Document> {

  /** 同库同哈希的未删除文档，没有则返回 null。 */
  @Select(
      "SELECT id FROM document WHERE kb_id = #{kbId} AND file_hash = #{hash} AND deleted = false "
          + "LIMIT 1")
  Long findDuplicate(@Param("kbId") long kbId, @Param("hash") String hash);

  /** READY / FAILED → PENDING（重新入库）。清掉上一次的错误信息。 */
  @Update(
      "UPDATE document SET status = 'PENDING', error_msg = NULL "
          + "WHERE id = #{id} AND deleted = false AND status IN ('READY', 'FAILED')")
  int markPendingForReindex(@Param("id") long id);

  /** 软删除，只允许 READY / FAILED：处理中的文档不能删（40902）。 */
  @Update(
      "UPDATE document SET deleted = true "
          + "WHERE id = #{id} AND deleted = false AND status IN ('READY', 'FAILED')")
  int softDelete(@Param("id") long id);

  /** 投递消息用：不过滤已删除的行（delete_doc 任务对应的文档已经被软删除）。 */
  @Select("SELECT id, kb_id, storage_path, file_hash FROM document WHERE id = #{id}")
  Document findFileInfo(@Param("id") long id);
}
