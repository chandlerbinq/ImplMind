package com.implmind.server.common.mybatis;

import com.baomidou.mybatisplus.extension.handlers.Jackson3TypeHandler;
import java.lang.reflect.Field;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import org.apache.ibatis.type.JdbcType;
import org.postgresql.util.PGobject;

/**
 * 把 Java 对象读写为 PostgreSQL {@code jsonb} 列。
 *
 * <p>MyBatis-Plus 自带的 {@link Jackson3TypeHandler} 用 {@code setString} 绑定参数，PostgreSQL 不会把 {@code
 * varchar} 隐式转成 {@code jsonb}，写入会报 “column is of type jsonb but expression is of type character
 * varying”。这里改用 {@link PGobject} 显式声明类型，只影响标注了本处理器的字段。
 *
 * <p>用法：{@code @TableName(autoResultMap = true)} + {@code @TableField(typeHandler =
 * JsonbTypeHandler.class)}。 见 docs/adr/0001-mybatis-plus-on-spring-boot-4.md。
 */
public class JsonbTypeHandler extends Jackson3TypeHandler {

  public JsonbTypeHandler(Class<?> type) {
    super(type);
  }

  public JsonbTypeHandler(Class<?> type, Field field) {
    super(type, field);
  }

  @Override
  public void setNonNullParameter(PreparedStatement ps, int i, Object parameter, JdbcType jdbcType)
      throws SQLException {
    PGobject json = new PGobject();
    json.setType("jsonb");
    json.setValue(toJson(parameter));
    ps.setObject(i, json);
  }
}
