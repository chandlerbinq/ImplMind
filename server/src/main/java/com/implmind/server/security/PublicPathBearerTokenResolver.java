package com.implmind.server.security;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.security.oauth2.server.resource.web.BearerTokenResolver;
import org.springframework.security.oauth2.server.resource.web.DefaultBearerTokenResolver;
import org.springframework.security.web.util.matcher.RequestMatcher;

/**
 * 公开的路径不解析 {@code Authorization} 头（docs/adr/0016 I3）。
 *
 * <p>Spring Security 的 Bearer 过滤器对每个带令牌的请求先验证，不看路径是不是 {@code permitAll}：过期的头会让登录和刷新接口也得到
 * 401。前端的请求拦截器 通常给所有请求加头，包括刷新令牌的那一个，于是令牌一过期刷新就失败、用户被踢回登录页。公开的路径本来就不需要令牌，直接忽略头里的内容。
 */
final class PublicPathBearerTokenResolver implements BearerTokenResolver {

  private final RequestMatcher publicRequests;
  private final BearerTokenResolver delegate = new DefaultBearerTokenResolver();

  PublicPathBearerTokenResolver(RequestMatcher publicRequests) {
    this.publicRequests = publicRequests;
  }

  @Override
  public String resolve(HttpServletRequest request) {
    return publicRequests.matches(request) ? null : delegate.resolve(request);
  }
}
