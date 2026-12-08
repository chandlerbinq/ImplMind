package com.implmind.server.common.trace;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.UUID;
import java.util.regex.Pattern;
import org.slf4j.MDC;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * 为每个请求确定 traceId：沿用调用方传入的合法值，否则新生成。
 *
 * <p>传入值会写进日志，属于不可信输入，只接受短的字母数字串，防止日志注入（换行、控制字符）和超长值。
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class TraceIdFilter extends OncePerRequestFilter {

  private static final Pattern VALID = Pattern.compile("[A-Za-z0-9_-]{1,64}");

  @Override
  protected void doFilterInternal(
      HttpServletRequest request, HttpServletResponse response, FilterChain chain)
      throws ServletException, IOException {
    String traceId = resolve(request.getHeader(TraceContext.HEADER));
    MDC.put(TraceContext.MDC_KEY, traceId);
    response.setHeader(TraceContext.HEADER, traceId);
    try {
      chain.doFilter(request, response);
    } finally {
      // 虚拟线程/线程池会复用线程，必须清理，否则 traceId 会串到下一个请求
      MDC.remove(TraceContext.MDC_KEY);
    }
  }

  private static String resolve(String incoming) {
    if (incoming != null && VALID.matcher(incoming).matches()) {
      return incoming;
    }
    return UUID.randomUUID().toString().replace("-", "").substring(0, 16);
  }
}
