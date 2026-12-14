package com.implmind.server.common.mybatis;

import java.sql.Array;
import java.sql.CallableStatement;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import org.apache.ibatis.type.BaseTypeHandler;
import org.apache.ibatis.type.JdbcType;

/**
 * 把 {@code List<Long>} 读写为 PostgreSQL 的 {@code bigint[]} 列（如 {@code conversation.kb_ids}）。
 *
 * <p>用法：{@code @TableName(autoResultMap = true)} + {@code @TableField(typeHandler =
 * BigintArrayTypeHandler.class)}。元素不允许为 null：库里的数组也不会有 null，读到就是数据损坏。
 */
public class BigintArrayTypeHandler extends BaseTypeHandler<List<Long>> {

  @Override
  public void setNonNullParameter(
      PreparedStatement ps, int i, List<Long> parameter, JdbcType jdbcType) throws SQLException {
    Array array = ps.getConnection().createArrayOf("bigint", parameter.toArray(Long[]::new));
    try {
      ps.setArray(i, array);
    } finally {
      array.free();
    }
  }

  @Override
  public List<Long> getNullableResult(ResultSet rs, String columnName) throws SQLException {
    return toList(rs.getArray(columnName));
  }

  @Override
  public List<Long> getNullableResult(ResultSet rs, int columnIndex) throws SQLException {
    return toList(rs.getArray(columnIndex));
  }

  @Override
  public List<Long> getNullableResult(CallableStatement cs, int columnIndex) throws SQLException {
    return toList(cs.getArray(columnIndex));
  }

  private static List<Long> toList(Array array) throws SQLException {
    if (array == null) {
      return null;
    }
    try {
      Object[] elements = (Object[]) array.getArray();
      List<Long> result = new ArrayList<>(elements.length);
      for (Object element : elements) {
        result.add(((Number) element).longValue());
      }
      return result;
    } finally {
      array.free();
    }
  }
}
