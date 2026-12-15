package com.implmind.server.user.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.implmind.server.user.entity.SysUser;
import java.util.List;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

/** 每个 mapper 接口都加 {@code @Mapper}：MyBatis-Plus 启动器按这个注解自动注册。 */
@Mapper
public interface SysUserMapper extends BaseMapper<SysUser> {

  @Select("SELECT * FROM sys_user WHERE username = #{username}")
  SysUser findByUsername(@Param("username") String username);

  @Update("UPDATE sys_user SET last_login_at = now() WHERE id = #{id}")
  int touchLastLogin(@Param("id") long id);

  /** 对全部已启用的管理员行加锁并返回他们的 id。必须在事务里调用。用户管理靠它保证"至少留一个可用的 管理员"在并发下也成立（ADR 0010）。 */
  @Select(
      "SELECT id FROM sys_user WHERE system_role = 'ADMIN' AND enabled = true ORDER BY id FOR UPDATE")
  List<Long> lockEnabledAdminIds();

  /** 初始管理员：两个实例同时启动时，后到的一个什么都不做。返回实际插入的行数。 */
  @Insert(
      "INSERT INTO sys_user (username, password_hash, display_name, system_role) "
          + "VALUES (#{username}, #{passwordHash}, #{displayName}, 'ADMIN') "
          + "ON CONFLICT (username) DO NOTHING")
  int insertAdminIfAbsent(
      @Param("username") String username,
      @Param("passwordHash") String passwordHash,
      @Param("displayName") String displayName);
}
