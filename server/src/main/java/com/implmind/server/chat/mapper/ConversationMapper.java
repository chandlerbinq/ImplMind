package com.implmind.server.chat.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.implmind.server.chat.entity.Conversation;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface ConversationMapper extends BaseMapper<Conversation> {

  /** 第一次提问时用它的前 30 个字做标题。条件 {@code title IS NULL}：不会覆盖已有的标题。 */
  @Update("UPDATE conversation SET title = #{title} WHERE id = #{id} AND title IS NULL")
  int setTitleIfAbsent(@Param("id") long id, @Param("title") String title);

  /** 有新的提问：会话列表按最近活动排序（ADR 0013）。 */
  @Update("UPDATE conversation SET updated_at = now() WHERE id = #{id}")
  int touch(@Param("id") long id);
}
