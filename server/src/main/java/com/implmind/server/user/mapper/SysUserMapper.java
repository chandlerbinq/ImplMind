package com.implmind.server.user.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.implmind.server.user.entity.SysUser;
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
