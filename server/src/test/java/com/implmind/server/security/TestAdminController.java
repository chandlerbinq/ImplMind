package com.implmind.server.security;

import com.implmind.server.common.response.ApiResponse;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 只在测试里存在的 ADMIN 接口，用来验证角色检查（{@code @PreAuthorize}）和 403 的响应格式。放在测试源码的扫描范围内， 所有
 * {@code @SpringBootTest} 共用同一个应用上下文，不会为它多启动一套容器。
 */
@RestController
@RequestMapping("/api/v1/_test")
public class TestAdminController {

  @GetMapping("/admin-only")
  @PreAuthorize("hasRole('ADMIN')")
  public ApiResponse<String> adminOnly() {
    return ApiResponse.ok("admin");
  }
}
