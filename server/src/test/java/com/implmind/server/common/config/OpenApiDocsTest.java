package com.implmind.server.common.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import com.implmind.server.ApiTestSupport;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import tools.jackson.databind.JsonNode;

/** 接口文档（ADR 0015）：新增接口漏了文档、标签、摘要或认证声明，这里就会失败。 */
class OpenApiDocsTest extends ApiTestSupport {

  /** 只在测试里存在的接口（security/TestAdminController），不属于对外的 API。 */
  private static final String TEST_ONLY_PREFIX = "/api/v1/_test/";

  private static final Set<String> PUBLIC_OPERATIONS =
      Set.of("POST /api/v1/auth/login", "POST /api/v1/auth/refresh");

  @Autowired
  @Qualifier("requestMappingHandlerMapping")
  RequestMappingHandlerMapping handlerMapping;

  private JsonNode spec;

  @BeforeEach
  void loadSpec() throws Exception {
    MvcResult result = mvc.perform(get("/api/docs/openapi")).andReturn();
    assertThat(result.getResponse().getStatus()).as("不登录也能取到文档").isEqualTo(200);
    spec = json.readTree(body(result));
  }

  /** 应用自己的全部接口：{@code "METHOD /path"}。 */
  private Set<String> applicationEndpoints() {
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

  private List<String> documentedOperations() {
    List<String> operations = new ArrayList<>();
    spec.path("paths")
        .properties()
        .forEach(path -> {
          if (path.getKey().startsWith(TEST_ONLY_PREFIX)) {
            return;
          }
          path.getValue()
              .properties()
              .forEach(op -> operations.add(op.getKey().toUpperCase() + " " + path.getKey()));
        });
    return operations;
  }

  private JsonNode operation(String verb, String path) {
    return spec.path("paths").path(path).path(verb.toLowerCase());
  }

  @Test
  void theSpecIsAnOpenApi3DocumentWithATitle() {
    assertThat(spec.path("openapi").asString()).startsWith("3.");
    assertThat(spec.path("info").path("title").asString()).isEqualTo("ImplMind 实施智库 API");
    assertThat(spec.path("info").path("description").asString())
        .contains("accessToken")
        .contains("traceId")
        .contains("ARCHITECTURE");
  }

  @Test
  void everyEndpointOfTheApplicationIsDocumentedAndNothingElseIs() {
    Set<String> actual = applicationEndpoints();

    assertThat(actual).hasSizeGreaterThanOrEqualTo(27);
    assertThat(documentedOperations()).containsExactlyInAnyOrderElementsOf(actual);
  }

  @Test
  void everyOperationHasATagAndASummary() {
    for (String endpoint : applicationEndpoints()) {
      String[] parts = endpoint.split(" ", 2);
      JsonNode op = operation(parts[0], parts[1]);
      assertThat(op.path("tags")).as(endpoint + " 的标签").isNotEmpty();
      assertThat(op.path("summary").asString()).as(endpoint + " 的摘要").isNotBlank();
    }
  }

  @Test
  void theBearerSchemeIsDefinedAndRequiredByDefault() {
    JsonNode scheme = spec.path("components").path("securitySchemes").path("bearerAuth");
    assertThat(scheme.path("type").asString()).isEqualTo("http");
    assertThat(scheme.path("scheme").asString()).isEqualTo("bearer");
    assertThat(scheme.path("bearerFormat").asString()).isEqualTo("JWT");
    assertThat(spec.path("security").get(0).has("bearerAuth")).isTrue();
  }

  @Test
  void onlyLoginAndRefreshAreMarkedAsNeedingNoToken() {
    Set<String> open = new TreeSet<>();
    for (String endpoint : applicationEndpoints()) {
      String[] parts = endpoint.split(" ", 2);
      JsonNode security = operation(parts[0], parts[1]).path("security");
      if (security.isArray() && security.isEmpty()) {
        open.add(endpoint);
      }
    }

    assertThat(open).containsExactlyInAnyOrderElementsOf(PUBLIC_OPERATIONS);
  }

  @Test
  void theChatEndpointDescribesTheEventStream() {
    JsonNode chat = operation("POST", "/api/v1/conversations/{id}/chat");

    assertThat(chat.path("responses").path("200").path("content").has("text/event-stream"))
        .isTrue();
    String description = chat.path("description").asString();
    assertThat(description).contains("`token`", "`citations`", "`done`", "`error`", "50002");
  }

  @Test
  void theUploadEndpointIsMultipartWithAFileField() {
    JsonNode upload = operation("POST", "/api/v1/kbs/{kbId}/documents");

    JsonNode schema = upload.path("requestBody").path("content").path("multipart/form-data");
    assertThat(schema.isMissingNode()).isFalse();
    assertThat(schema.toString()).contains("\"file\"").contains("binary");
  }

  @Test
  void frameworkAndSecurityObjectsDoNotLeakIntoTheParameters() {
    for (String endpoint : applicationEndpoints()) {
      String[] parts = endpoint.split(" ", 2);
      JsonNode op = operation(parts[0], parts[1]);
      for (JsonNode parameter : op.path("parameters")) {
        assertThat(parameter.path("name").asString())
            .as(endpoint)
            .isNotIn("user", "response", "request", "principal");
      }
      if (parts[0].equals("GET") || parts[0].equals("DELETE")) {
        assertThat(op.has("requestBody")).as(endpoint + " 不应该有请求体").isFalse();
      }
    }
    assertThat(spec.path("components").path("schemas").has("AuthUser")).isFalse();
  }

  @Test
  void idsAreDocumentedAsStrings() {
    JsonNode kb = spec.path("components").path("schemas").path("KbView").path("properties");

    assertThat(kb.path("id").path("type").asString()).isEqualTo("string");
    assertThat(kb.path("createdBy").path("type").asString()).isEqualTo("string");
  }

  @Test
  void paginationParametersCarryTheirLimits() {
    JsonNode parameters = operation("GET", "/api/v1/kbs").path("parameters");

    JsonNode size = null;
    JsonNode page = null;
    for (JsonNode parameter : parameters) {
      if (parameter.path("name").asString().equals("size")) {
        size = parameter;
      }
      if (parameter.path("name").asString().equals("page")) {
        page = parameter;
      }
    }
    assertThat(page).isNotNull();
    assertThat(page.path("schema").path("minimum").asInt()).isEqualTo(1);
    assertThat(size).isNotNull();
    assertThat(size.path("schema").path("default").asInt()).isEqualTo(20);
    assertThat(size.path("schema").path("maximum").asInt()).isEqualTo(100);
  }

  @Test
  void theUiEntryRedirectsToTheUiAndTheUiNeedsNoLogin() throws Exception {
    MvcResult entry = mvc.perform(get("/api/docs")).andReturn();
    assertThat(entry.getResponse().getStatus()).isEqualTo(302);
    assertThat(entry.getResponse().getHeader("Location")).endsWith("/api/swagger-ui/index.html");

    assertThat(mvc.perform(get("/api/swagger-ui/index.html")).andReturn().getResponse().getStatus())
        .isEqualTo(200);
    assertThat(
            mvc.perform(get("/api/docs/openapi/swagger-config"))
                .andReturn()
                .getResponse()
                .getStatus())
        .isEqualTo(200);
  }

  @Test
  void documentingTheApiDoesNotOpenUpTheApiItself() throws Exception {
    assertError(getWith("/api/v1/kbs", null), 401, 40101);
    assertError(getWith("/api/v1/users", null), 401, 40101);
    assertError(getWith("/api/v1/conversations", null), 401, 40101);
  }
}
