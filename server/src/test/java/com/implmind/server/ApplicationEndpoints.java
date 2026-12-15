package com.implmind.server;

import java.util.Set;
import java.util.TreeSet;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

/** 应用自己的全部接口，供"每个接口都有文档""匿名访问都被拒绝"这类逐个核对的测试使用。 */
public final class ApplicationEndpoints {

  /** 只在测试里存在的接口（security/TestAdminController），不属于对外的 API。 */
  public static final String TEST_ONLY_PREFIX = "/api/v1/_test/";

  private ApplicationEndpoints() {}

  /** {@code "METHOD /path/{variable}"}，按字母顺序。 */
  public static Set<String> all(RequestMappingHandlerMapping handlerMapping) {
    Set<String> endpoints = new TreeSet<>();
    for (var entry : handlerMapping.getHandlerMethods().entrySet()) {
      RequestMappingInfo info = entry.getKey();
      HandlerMethod method = entry.getValue();
      if (!method.getBeanType().getPackageName().startsWith("com.implmind.server")) {
        continue;
      }
      for (String pattern : info.getPathPatternsCondition().getPatternValues()) {
        if (pattern.startsWith(TEST_ONLY_PREFIX)) {
          continue;
        }
        for (RequestMethod verb : info.getMethodsCondition().getMethods()) {
          endpoints.add(verb.name() + " " + pattern);
        }
      }
    }
    return endpoints;
  }
}
