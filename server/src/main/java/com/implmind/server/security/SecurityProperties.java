package com.implmind.server.security;

import java.nio.charset.StandardCharsets;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * 认证相关配置（环境变量见 .env.example）。密钥不合格时启动失败，而不是带着弱密钥运行。
 *
 * <p>{@link #toString()} 不输出密钥和口令：配置对象可能被打进日志。
 */
@ConfigurationProperties(prefix = "implmind.security")
public record SecurityProperties(
    String jwtSecret,
    @DefaultValue("30") int accessTtlMinutes,
    @DefaultValue("7") int refreshTtlDays,
    @DefaultValue("admin") String adminUsername,
    @DefaultValue("") String adminPassword,
    @DefaultValue("5") int loginMaxFailures,
    @DefaultValue("15") int loginLockMinutes) {

  public static final int MIN_SECRET_BYTES = 32;

  public SecurityProperties {
    if (jwtSecret == null
        || jwtSecret.getBytes(StandardCharsets.UTF_8).length < MIN_SECRET_BYTES
        || jwtSecret.startsWith("change_me")) {
      throw new IllegalArgumentException(
          "JWT_SECRET 必须至少 " + MIN_SECRET_BYTES + " 字节，且不能是示例值。生成：openssl rand -base64 48");
    }
    if (accessTtlMinutes < 1
        || refreshTtlDays < 1
        || loginMaxFailures < 1
        || loginLockMinutes < 1) {
      throw new IllegalArgumentException("token 有效期、登录失败次数、锁定时长都必须 >= 1");
    }
  }

  @Override
  public String toString() {
    return "SecurityProperties{jwtSecret=***, adminPassword=***, accessTtlMinutes="
        + accessTtlMinutes
        + ", refreshTtlDays="
        + refreshTtlDays
        + "}";
  }
}
