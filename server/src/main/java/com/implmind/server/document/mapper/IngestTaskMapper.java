package com.implmind.server.document.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.implmind.server.document.entity.IngestTask;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface IngestTaskMapper extends BaseMapper<IngestTask> {

  /** 投递成功后记录时间。条件 {@code published_at IS NULL}：重复调用不会改写第一次的时间。 */
  @Update("UPDATE ingest_task SET published_at = now() WHERE id = #{id} AND published_at IS NULL")
  int markPublished(@Param("id") long id);

  /**
   * 已经投递成功（有 {@code published_at}）、却过了 afterSeconds 秒仍是 PENDING 的任务（ADR 0016 I5）： 消息在 Worker
   * 认领之前丢了（Redis 崩溃时 AOF 最多丢 1 秒，或被 MAXLEN 裁剪），文档会永远停在 PENDING。 重复的消息无害：Worker 靠条件更新认领任务，已完成的直接确认。
   */
  @Select(
      "SELECT * FROM ingest_task WHERE status = 'PENDING' "
          + "AND published_at < now() - make_interval(secs => #{afterSeconds}) "
          + "ORDER BY id LIMIT #{limit}")
  List<IngestTask> findPublishedButStillPending(
      @Param("afterSeconds") double afterSeconds, @Param("limit") int limit);

  /** 重投之后刷新投递时间，否则每一轮补偿都会再投一次。只动仍是 PENDING 的任务。 */
  @Update("UPDATE ingest_task SET published_at = now() WHERE id = #{id} AND status = 'PENDING'")
  int refreshPublishedAt(@Param("id") long id);

  /** 补偿投递要处理的任务：还没投递成功、仍是 PENDING、创建超过 minAgeSeconds 秒。 */
  @Select(
      "SELECT * FROM ingest_task WHERE status = 'PENDING' AND published_at IS NULL "
          + "AND created_at < now() - make_interval(secs => #{minAgeSeconds}) "
          + "ORDER BY id LIMIT #{limit}")
  List<IngestTask> findUnpublished(
      @Param("minAgeSeconds") double minAgeSeconds, @Param("limit") int limit);
}
