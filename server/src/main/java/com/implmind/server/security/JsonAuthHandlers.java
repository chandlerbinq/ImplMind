package com.implmind.server.security;

import com.implmind.server.common.exception.ErrorCode;
import com.implmind.server.common.response.ApiResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.AuthenticationServiceException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.oauth2.jwt.JwtValidationException;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.security.web.access.AccessDeniedHandler;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

/**
 * 过滤器链里的 401 和 403：这里的异常到不了 {@code @RestControllerAdvice}，所以单独写出统一格式的响应。 {@code TraceIdFilter}
 * 在安全过滤器之前，所以响应里有 traceId。
 */
@Component
public class JsonAuthHandlers implements AuthenticationEntryPoint, AccessDeniedHandler {

  private static final Logger log = LoggerFactory.getLogger(JsonAuthHandlers.class);

  private final JsonMapper json;

  public JsonAuthHandlers(JsonMapper json) {
    this.json = json;
  }

  @Override
  public void commence(
      HttpServletRequest request, HttpServletResponse response, AuthenticationException ex)
      throws IOException {
    if (ex instanceof AuthenticationServiceException) {
      // 读用户时数据库出错：不是客户端的问题，不能回 401 让前端把用户踢回登录页
      log.error("认证时出现内部错误", ex);
      write(
          response,
          500,
          ApiResponse.error(ErrorCode.INTERNAL_ERROR, ErrorCode.INTERNAL_ERROR.message()));
      return;
    }
    ErrorCode code = isExpired(ex) ? ErrorCode.TOKEN_EXPIRED : ErrorCode.UNAUTHORIZED;
    response.setHeader("WWW-Authenticate", "Bearer");
    write(response, 401, ApiResponse.error(code, code.message()));
  }

  @Override
  public void handle(
      HttpServletRequest request, HttpServletResponse response, AccessDeniedException ex)
      throws IOException {
    write(response, 403, ApiResponse.error(ErrorCode.FORBIDDEN, ErrorCode.FORBIDDEN.message()));
  }

  /** JWT 过期：解码器抛的 JwtValidationException 里带 "Jwt expired at ..."。 */
  static boolean isExpired(Throwable ex) {
    for (Throwable t = ex; t != null; t = t.getCause()) {
      if (t instanceof JwtValidationException validation
          && validation.getErrors().stream()
              .anyMatch(e ->
                  e.getDescription() != null && e.getDescription().startsWith("Jwt expired"))) {
        return true;
      }
    }
    return false;
  }

  private void write(HttpServletResponse response, int status, ApiResponse<Void> body)
      throws IOException {
    response.setStatus(status);
    response.setContentType(MediaType.APPLICATION_JSON_VALUE);
    response.setCharacterEncoding("UTF-8");
    response.getWriter().write(json.writeValueAsString(body));
  }
}
