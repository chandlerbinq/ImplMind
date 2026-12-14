package com.implmind.server.feedback.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.implmind.server.feedback.entity.Feedback;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface FeedbackMapper extends BaseMapper<Feedback> {

  /** 用户自己的、未删除会话里的消息。别人的、不存在的、会话已删除的都查不到（调用方统一当作 40400，不暴露消息 id 是否存在）。 */
  @Select(
      "SELECT m.role AS role, m.status AS status FROM message m "
          + "JOIN conversation c ON c.id = m.conversation_id AND c.deleted = false "
          + "WHERE m.id = #{messageId} AND c.user_id = #{userId}")
  FeedbackTarget findTarget(@Param("messageId") long messageId, @Param("userId") long userId);

  /**
   * 新增，已有则更新评分和评论。{@code handled} 不动：管理员已经处理过的反馈，用户改了评分也不要变回未处理。并发提交由 {@code ON CONFLICT}
   * 处理，不会撞唯一约束。
   */
  @Insert(
      "INSERT INTO feedback (message_id, user_id, rating, comment) "
          + "VALUES (#{messageId}, #{userId}, #{rating}, #{comment}) "
          + "ON CONFLICT (message_id) DO UPDATE "
          + "SET rating = EXCLUDED.rating, comment = EXCLUDED.comment")
  int upsert(
      @Param("messageId") long messageId,
      @Param("userId") long userId,
      @Param("rating") int rating,
      @Param("comment") String comment);
}
