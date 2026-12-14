package com.implmind.server.kb.mapper;

import com.baomidou.mybatisplus.core.metadata.IPage;
import java.util.List;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

/** {@code kb_member} 表，主键是 (kb_id, user_id)，所以不继承 BaseMapper（它按单列 id 操作）。 */
@Mapper
public interface KbMemberMapper {

  String MEMBER_COLUMNS =
      "SELECT m.user_id AS userId, u.username AS username, u.display_name AS displayName, "
          + "u.enabled AS enabled, m.role AS role, m.created_at AS createdAt "
          + "FROM kb_member m JOIN sys_user u ON u.id = m.user_id ";

  /** 用户的全部成员关系，已删除的知识库不算。 */
  @Select(
      "SELECT m.kb_id AS kbId, m.role AS role FROM kb_member m "
          + "JOIN knowledge_base k ON k.id = m.kb_id AND k.deleted = false "
          + "WHERE m.user_id = #{userId}")
  List<KbRoleRow> findRolesByUser(@Param("userId") long userId);

  @Select("SELECT user_id FROM kb_member WHERE kb_id = #{kbId}")
  List<Long> findUserIdsByKb(@Param("kbId") long kbId);

  @Select(MEMBER_COLUMNS + "WHERE m.kb_id = #{kbId} ORDER BY u.username, m.user_id")
  IPage<MemberRow> pageByKb(IPage<MemberRow> page, @Param("kbId") long kbId);

  @Select(MEMBER_COLUMNS + "WHERE m.kb_id = #{kbId} AND m.user_id = #{userId}")
  MemberRow findOne(@Param("kbId") long kbId, @Param("userId") long userId);

  /** 已是成员就更新角色（ADR 0011）。 */
  @Insert(
      "INSERT INTO kb_member (kb_id, user_id, role) VALUES (#{kbId}, #{userId}, #{role}) "
          + "ON CONFLICT (kb_id, user_id) DO UPDATE SET role = EXCLUDED.role")
  int upsert(@Param("kbId") long kbId, @Param("userId") long userId, @Param("role") String role);

  @Delete("DELETE FROM kb_member WHERE kb_id = #{kbId} AND user_id = #{userId}")
  int delete(@Param("kbId") long kbId, @Param("userId") long userId);
}
