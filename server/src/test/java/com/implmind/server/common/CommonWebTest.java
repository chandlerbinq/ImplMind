package com.implmind.server.common;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.implmind.server.PermitAllSecurityConfig;
import com.implmind.server.common.exception.BusinessException;
import com.implmind.server.common.exception.ErrorCode;
import com.implmind.server.common.exception.GlobalExceptionHandler;
import com.implmind.server.common.response.ApiResponse;
import com.implmind.server.common.trace.TraceContext;
import com.implmind.server.common.trace.TraceIdFilter;
import jakarta.validation.ConstraintViolationException;
import jakarta.validation.Validation;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 统一响应、全局异常处理、traceId 过滤器。只加载 Web 层，不需要数据库和 Docker。 */
@WebMvcTest(CommonWebTest.TestController.class)
// 测试类的内部类不会被组件扫描，必须显式导入
@Import({
  GlobalExceptionHandler.class,
  TraceIdFilter.class,
  CommonWebTest.TestController.class,
  PermitAllSecurityConfig.class
})
class CommonWebTest {

  @Autowired MockMvc mockMvc;

  // ---------- 统一响应 + traceId ----------

  @Test
  void successIsWrappedAndCarriesTraceIdInHeaderAndBody() throws Exception {
    MvcResult result =
        mockMvc
            .perform(get("/test/ok"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(0))
            .andExpect(jsonPath("$.message").value("ok"))
            .andExpect(jsonPath("$.data.k").value("v"))
            .andExpect(jsonPath("$.traceId").isNotEmpty())
            .andReturn();

    String headerTraceId = result.getResponse().getHeader(TraceContext.HEADER);
    assertThat(headerTraceId).isNotBlank().hasSize(16);
    mockMvc
        .perform(get("/test/ok"))
        .andExpect(jsonPath("$.traceId").value(not(headerTraceId))); // 每个请求独立
  }

  @Test
  void validIncomingTraceIdIsReused() throws Exception {
    mockMvc
        .perform(get("/test/ok").header(TraceContext.HEADER, "abc-123_XYZ"))
        .andExpect(header().string(TraceContext.HEADER, "abc-123_XYZ"))
        .andExpect(jsonPath("$.traceId").value("abc-123_XYZ"));
  }

  @Test
  void invalidIncomingTraceIdIsReplaced() throws Exception {
    // 含空格和 HTML 字符，以及超过 64 位：都不能原样进入日志和响应
    for (String bad : new String[] {"bad id!<script>", "a".repeat(65), ""}) {
      MvcResult result =
          mockMvc
              .perform(get("/test/ok").header(TraceContext.HEADER, bad))
              .andExpect(status().isOk())
              .andReturn();
      String traceId = result.getResponse().getHeader(TraceContext.HEADER);
      assertThat(traceId).isNotEqualTo(bad).matches("[a-f0-9]{16}");
    }
  }

  @Test
  void traceIdIsClearedFromThreadAfterRequest() throws Exception {
    mockMvc.perform(get("/test/ok")).andExpect(status().isOk());
    assertThat(TraceContext.current()).isNull();

    mockMvc.perform(get("/test/boom")).andExpect(status().isInternalServerError());
    assertThat(TraceContext.current()).isNull();
  }

  // ---------- 业务异常 ----------

  @Test
  void businessExceptionUsesCodeAndMatchingHttpStatus() throws Exception {
    mockMvc
        .perform(get("/test/business"))
        .andExpect(status().isForbidden())
        .andExpect(jsonPath("$.code").value(40301))
        .andExpect(jsonPath("$.message").value("无权访问该知识库"))
        .andExpect(jsonPath("$.data").value(nullValue()))
        .andExpect(jsonPath("$.traceId").isNotEmpty());
  }

  @Test
  void businessExceptionCanCarryCustomMessage() throws Exception {
    mockMvc
        .perform(get("/test/business-custom"))
        .andExpect(status().isNotFound())
        .andExpect(jsonPath("$.code").value(40401))
        .andExpect(jsonPath("$.message").value("文档 7 不存在"));
  }

  @Test
  void everyErrorCodeMapsToHttpStatusFromItsFirstThreeDigits() {
    for (ErrorCode code : ErrorCode.values()) {
      if (code == ErrorCode.OK) {
        assertThat(code.httpStatus()).isEqualTo(200);
      } else {
        assertThat(code.httpStatus()).as(code.name()).isEqualTo(code.code() / 100);
        assertThat(code.code()).as(code.name()).isBetween(40000, 59999);
      }
    }
  }

  // ---------- 参数校验：不回显用户提交的值 ----------

  @Test
  void bodyValidationFailureReportsFieldsButNotSubmittedValues() throws Exception {
    mockMvc
        .perform(
            post("/test/validate")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"\",\"code\":\"super-secret-value\"}"))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.code").value(40001))
        .andExpect(jsonPath("$.message").value(containsString("name")))
        .andExpect(jsonPath("$.message").value(containsString("code")))
        .andExpect(jsonPath("$.message").value(not(containsString("super-secret-value"))));
  }

  @Test
  void malformedJsonDoesNotLeakParserDetails() throws Exception {
    mockMvc
        .perform(
            post("/test/validate").contentType(MediaType.APPLICATION_JSON).content("{not json"))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.code").value(40001))
        .andExpect(jsonPath("$.message").value("请求体格式错误"));
  }

  @Test
  void requestParamConstraintViolationIs40001() throws Exception {
    mockMvc
        .perform(get("/test/param").param("page", "0"))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.code").value(40001));
  }

  @Test
  void constraintViolationExceptionFromServiceLayerIs40001() throws Exception {
    mockMvc
        .perform(get("/test/constraint"))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.code").value(40001))
        .andExpect(jsonPath("$.message").value(containsString("name")));
  }

  // ---------- 框架层异常也走统一格式 ----------

  @Test
  void unknownPathIs40400WithJsonBody() throws Exception {
    mockMvc
        .perform(get("/no/such/path").accept(MediaType.TEXT_HTML))
        .andExpect(status().isNotFound())
        .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
        .andExpect(jsonPath("$.code").value(40400))
        .andExpect(jsonPath("$.traceId").isNotEmpty());
  }

  @Test
  void wrongMethodIs40500() throws Exception {
    mockMvc
        .perform(post("/test/ok"))
        .andExpect(status().isMethodNotAllowed())
        .andExpect(jsonPath("$.code").value(40500));
  }

  @Test
  void uploadTooLargeIs41300WithMatchingMessage() throws Exception {
    mockMvc
        .perform(get("/test/too-large"))
        .andExpect(status().isContentTooLarge())
        .andExpect(jsonPath("$.code").value(41300))
        .andExpect(jsonPath("$.message").value("文件过大"));
  }

  /** 框架层的 415 与业务校验的 41500（文件类型不支持）必须是不同的错误码。 */
  @Test
  void wrongContentTypeIs41501NotTheFileTypeCode() throws Exception {
    mockMvc
        .perform(post("/test/validate").contentType(MediaType.TEXT_PLAIN).content("x"))
        .andExpect(status().isUnsupportedMediaType())
        .andExpect(jsonPath("$.code").value(41501))
        .andExpect(jsonPath("$.message").value("请求内容类型不支持"));
  }

  @Test
  void businessFileTypeErrorKeepsCode41500() throws Exception {
    mockMvc
        .perform(get("/test/bad-file-type"))
        .andExpect(status().isUnsupportedMediaType())
        .andExpect(jsonPath("$.code").value(41500))
        .andExpect(jsonPath("$.message").value("文件类型不支持"));
  }

  @Test
  void unacceptableResponseTypeIs40600() throws Exception {
    mockMvc
        .perform(get("/test/ok").accept(MediaType.APPLICATION_XML))
        .andExpect(status().isNotAcceptable())
        .andExpect(jsonPath("$.code").value(40600))
        .andExpect(jsonPath("$.message").value("不支持请求的响应类型"));
  }

  @Test
  void unexpectedExceptionIs50000AndHidesDetails() throws Exception {
    mockMvc
        .perform(get("/test/boom"))
        .andExpect(status().isInternalServerError())
        .andExpect(jsonPath("$.code").value(50000))
        .andExpect(jsonPath("$.message").value("服务内部错误"))
        .andExpect(content().string(not(containsString("jdbc:postgresql"))))
        .andExpect(content().string(not(containsString("IllegalState"))));
  }

  // ---------- 仅测试使用的控制器 ----------

  record Body(@NotBlank String name, @Size(max = 5) String code) {}

  @RestController
  @RequestMapping("/test")
  static class TestController {

    @GetMapping("/ok")
    ApiResponse<Map<String, String>> ok() {
      return ApiResponse.ok(Map.of("k", "v"));
    }

    @GetMapping("/business")
    ApiResponse<Void> business() {
      throw new BusinessException(ErrorCode.KB_ACCESS_DENIED);
    }

    @GetMapping("/business-custom")
    ApiResponse<Void> businessCustom() {
      throw new BusinessException(ErrorCode.DOCUMENT_NOT_FOUND, "文档 7 不存在");
    }

    @PostMapping("/validate")
    ApiResponse<Void> validate(@Validated @RequestBody Body body) {
      return ApiResponse.ok();
    }

    @GetMapping("/param")
    ApiResponse<Void> param(@RequestParam @Min(1) int page) {
      return ApiResponse.ok();
    }

    @GetMapping("/constraint")
    ApiResponse<Void> constraint() {
      var validator = Validation.buildDefaultValidatorFactory().getValidator();
      throw new ConstraintViolationException(validator.validate(new Body("", "ok")));
    }

    @GetMapping("/boom")
    ApiResponse<Void> boom() {
      throw new IllegalStateException("jdbc:postgresql://db:5432/implmind password=hunter2");
    }

    @GetMapping("/too-large")
    ApiResponse<Void> tooLarge() {
      throw new org.springframework.web.multipart.MaxUploadSizeExceededException(1024);
    }

    @GetMapping("/bad-file-type")
    ApiResponse<Void> badFileType() {
      throw new BusinessException(ErrorCode.UNSUPPORTED_FILE_TYPE);
    }
  }
}
