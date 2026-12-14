package com.implmind.server.chat;

import java.net.URI;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * 调用 Python AI 服务的配置（环境变量 {@code AI_BASE_URL}、{@code INTERNAL_TOKEN}，见 .env.example）。
 *
 * <p>{@link #toString()} 不输出密钥：配置对象可能被打进日志。
 *
 * @param baseUrl 只含协议、主机和端口，如 {@code http://localhost:8000}；结尾的 {@code /} 会去掉
 * @param internalToken 与 Python 共享的密钥，至少 16 个字符（Python 启动时做同样的检查）
 * @param connectTimeout 建立连接的超时
 */
@ConfigurationProperties(prefix = "implmind.ai")
public record AiProperties(
    String baseUrl, String internalToken, @DefaultValue("3s") Duration connectTimeout) {

  public static final int MIN_TOKEN_CHARS = 16;

  public AiProperties {
    baseUrl = normalize(baseUrl);
    if (internalToken == null || internalToken.length() < MIN_TOKEN_CHARS) {
      throw new IllegalArgumentException(
          "INTERNAL_TOKEN 必须至少 " + MIN_TOKEN_CHARS + " 个字符。生成：openssl rand -hex 32");
    }
    if (connectTimeout.isZero() || connectTimeout.isNegative()) {
      throw new IllegalArgumentException("连接超时必须大于 0");
    }
  }

  /** 拼出 Python 接口的完整地址，{@code path} 以 {@code /} 开头。 */
  public URI endpoint(String path) {
    return URI.create(baseUrl + path);
  }

  private static String normalize(String raw) {
    String problem = "AI_BASE_URL 必须是 http://主机[:端口] 或 https://主机[:端口]，不含路径、账号、参数";
    if (raw == null) {
      throw new IllegalArgumentException(problem);
    }
    URI uri;
    try {
      uri = URI.create(raw.strip());
    } catch (IllegalArgumentException e) {
      throw new IllegalArgumentException(problem);
    }
    boolean schemeOk = "http".equals(uri.getScheme()) || "https".equals(uri.getScheme());
    boolean pathOk =
        uri.getRawPath() == null || uri.getRawPath().isEmpty() || "/".equals(uri.getRawPath());
    if (!schemeOk
        || uri.getHost() == null
        || uri.getRawUserInfo() != null
        || uri.getRawQuery() != null
        || uri.getRawFragment() != null
        || !pathOk) {
      throw new IllegalArgumentException(problem);
    }
    String text = raw.strip();
    return text.endsWith("/") ? text.substring(0, text.length() - 1) : text;
  }

  @Override
  public String toString() {
    return "AiProperties{baseUrl="
        + baseUrl
        + ", internalToken=***, connectTimeout="
        + connectTimeout
        + "}";
  }
}
