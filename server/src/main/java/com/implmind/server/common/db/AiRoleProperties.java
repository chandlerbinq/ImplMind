package com.implmind.server.common.db;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Python 专用数据库角色的口令（环境变量 {@code AI_DB_PASSWORD}，见 .env.example，决定见 docs/adr/0014）。
 *
 * <p>{@link #toString()} 不输出口令：配置对象可能被打进日志。
 */
@ConfigurationProperties(prefix = "implmind.ai-role")
public record AiRoleProperties(String password) {

  public static final String ROLE = "implmind_ai";
  public static final int MIN_PASSWORD_CHARS = 16;

  public AiRoleProperties {
    if (password == null
        || password.length() < MIN_PASSWORD_CHARS
        || password.indexOf('\u0000') >= 0) {
      throw new IllegalArgumentException(
          "AI_DB_PASSWORD 必须至少 " + MIN_PASSWORD_CHARS + " 个字符。生成：openssl rand -hex 32");
    }
  }

  @Override
  public String toString() {
    return "AiRoleProperties{password=***}";
  }
}
