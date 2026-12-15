package com.implmind.server.common.config;

import static org.assertj.core.api.Assertions.assertThat;

import com.implmind.server.ApiTestSupport;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;

/** {@code API_DOCS_ENABLED=false}：文档和界面都不再注册，访问得到和任何未知路径一样的结果（ADR 0015）。 */
@SpringBootTest(
    properties = {"springdoc.api-docs.enabled=false", "springdoc.swagger-ui.enabled=false"})
class ApiDocsDisabledTest extends ApiTestSupport {

  private static final String[] PATHS = {
    "/api/docs",
    "/api/docs/openapi",
    "/api/docs/openapi/swagger-config",
    "/api/swagger-ui/index.html"
  };

  @Test
  void withoutALoginTheDocsPathsAreAsClosedAsAnyUnknownPath() throws Exception {
    for (String path : PATHS) {
      assertError(getWith(path, null), 401, 40101);
    }
    assertError(getWith("/api/no-such-thing", null), 401, 40101);
  }

  @Test
  void evenWithALoginThereIsNothingThere() throws Exception {
    createUser("alice", PASSWORD, "MEMBER", true);
    String token = accessTokenOf("alice", PASSWORD);

    for (String path : PATHS) {
      assertThat(getWith(path, token).getResponse().getStatus()).as(path).isEqualTo(404);
    }
  }
}
