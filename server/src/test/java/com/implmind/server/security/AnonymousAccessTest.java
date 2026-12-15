package com.implmind.server.security;

import static org.assertj.core.api.Assertions.assertThat;

import com.implmind.server.ApiTestSupport;
import com.implmind.server.ApplicationEndpoints;
import java.util.Set;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

/**
 * 权限检查是"默认放行、逐个加锁"的结构（ADR 0016 S6）：新接口如果忘了加规则，会对所有登录用户开放。 至少保证它不会对匿名用户开放：遍历全部接口，不带令牌调用，除了登录和刷新都必须得到
 * 401。
 */
class AnonymousAccessTest extends ApiTestSupport {

  private static final Set<String> PUBLIC =
      Set.of("POST /api/v1/auth/login", "POST /api/v1/auth/refresh");

  @Autowired
  @Qualifier("requestMappingHandlerMapping")
  RequestMappingHandlerMapping handlerMapping;

  private MvcResult callAnonymously(String endpoint) throws Exception {
    String[] parts = endpoint.split(" ", 2);
    String path = parts[1].replaceAll("\\{[^}]+}", "1"); // 路径变量随便填一个
    return mvc.perform(
            MockMvcRequestBuilders.request(HttpMethod.valueOf(parts[0]), path)
                .contentType(
                    path.endsWith("/documents") && parts[0].equals("POST")
                        ? MediaType.MULTIPART_FORM_DATA
                        : MediaType.APPLICATION_JSON)
                .content("{}"))
        .andReturn();
  }

  @Test
  void everyEndpointExceptLoginAndRefreshRefusesAnAnonymousCaller() throws Exception {
    Set<String> endpoints = ApplicationEndpoints.all(handlerMapping);
    assertThat(endpoints).hasSizeGreaterThanOrEqualTo(27).containsAll(PUBLIC);

    Set<String> notRefused = new TreeSet<>();
    for (String endpoint : endpoints) {
      if (PUBLIC.contains(endpoint)) {
        continue;
      }
      MvcResult result = callAnonymously(endpoint);
      if (result.getResponse().getStatus() != 401) {
        notRefused.add(endpoint + " -> " + result.getResponse().getStatus());
      }
    }

    assertThat(notRefused).as("匿名调用没有得到 401 的接口").isEmpty();
  }

  @Test
  void loginAndRefreshAreReachableWithoutAToken() throws Exception {
    for (String endpoint : PUBLIC) {
      MvcResult result = callAnonymously(endpoint);

      // 空的请求体到达了控制器，被参数校验拒绝（400），而不是被认证拒绝（401）
      assertThat(result.getResponse().getStatus()).as(endpoint).isEqualTo(400);
    }
  }
}
