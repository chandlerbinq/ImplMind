package com.implmind.server.common.config;

import io.swagger.v3.oas.models.Components;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.info.Info;
import io.swagger.v3.oas.models.security.SecurityRequirement;
import io.swagger.v3.oas.models.security.SecurityScheme;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** 接口文档的整体说明（docs/adr/0015）。每个接口的摘要写在控制器上。 */
@Configuration
public class OpenApiConfig {

  static final String BEARER = "bearerAuth";

  @Bean
  OpenAPI implmindOpenApi() {
    return new OpenAPI()
        .info(
            new Info()
                .title("ImplMind 实施智库 API")
                .version("v1")
                .description(
                    """
                    面向现场实施团队的企业知识库问答平台。

                    **怎么试用**：先调用「认证 / 登录」，把返回的 `accessToken` 填进右上角的 Authorize，\
                    之后所有接口都会带上它。`accessToken` 30 分钟有效，过期用 `refreshToken` 刷新。

                    **统一响应**：`{"code": 0, "message": "ok", "data": …, "traceId": "…"}`。\
                    `code` 为 0 表示成功，否则是业务错误码；HTTP 状态码与错误码前三位一致（如 40301 → 403）。\
                    错误码表见仓库的 `docs/ARCHITECTURE.md` 5.2 节。出问题时把 `traceId` 带上，它也在响应头 `X-Trace-Id` 里。

                    **约定**：ID 在 JSON 里是字符串（避免前端精度丢失）；时间是带时区的 ISO 8601；\
                    分页参数 `page`（从 1 开始）、`size`，响应是 `{items, total, page, size}`。
                    """))
        .components(
            new Components()
                .addSecuritySchemes(
                    BEARER,
                    new SecurityScheme()
                        .type(SecurityScheme.Type.HTTP)
                        .scheme("bearer")
                        .bearerFormat("JWT")))
        // 默认所有接口都要令牌；登录和刷新在控制器上用 @SecurityRequirements 去掉它
        .addSecurityItem(new SecurityRequirement().addList(BEARER));
  }
}
