package com.implmind.server.user.controller;

import com.implmind.server.common.response.ApiResponse;
import com.implmind.server.common.response.PageResponse;
import com.implmind.server.user.dto.CreateUserRequest;
import com.implmind.server.user.dto.ResetPasswordRequest;
import com.implmind.server.user.dto.UpdateUserRequest;
import com.implmind.server.user.dto.UserView;
import com.implmind.server.user.service.UserService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 用户管理，仅 ADMIN。角色检查在 SecurityConfig 的 URL 规则里（过滤器链，先于参数解析和校验）， 所以 MEMBER 带着错误的请求体也得到 403，而不是 400。
 */
@Tag(name = "用户（管理员）", description = "仅管理员。不提供删除用户：用户被知识库、文档、会话引用，禁用即可。")
@RestController
@RequestMapping("/api/v1/users")
@Validated
public class UserController {

  private final UserService users;

  public UserController(UserService users) {
    this.users = users;
  }

  @Operation(summary = "用户列表（分页）", description = "按 id 升序，不含密码哈希。")
  @GetMapping
  public ApiResponse<PageResponse<UserView>> list(
      @RequestParam(defaultValue = "1") @Min(1) int page,
      @RequestParam(defaultValue = "20") @Min(1) @Max(100) int size) {
    return ApiResponse.ok(users.list(page, size));
  }

  @Operation(
      summary = "创建用户",
      description = "用户名 1–64 个字符，只允许字母、数字和 `_ . @ -`，区分大小写，创建后不能改；重名 40903。")
  @PostMapping
  public ApiResponse<UserView> create(@Valid @RequestBody CreateUserRequest request) {
    return ApiResponse.ok(users.create(request));
  }

  @Operation(
      summary = "修改用户（部分更新）",
      description = "没传的字段不变，`email` 传空串表示清除。禁用时作废该用户的全部 refresh token；会让系统没有已启用的管理员时返回 40904。")
  @PutMapping("/{id}")
  public ApiResponse<UserView> update(
      @PathVariable long id, @Valid @RequestBody UpdateUserRequest request) {
    return ApiResponse.ok(users.update(id, request));
  }

  @Operation(summary = "重置密码", description = "作废该用户的全部 refresh token，并清除登录锁定。管理员也用它改自己的密码。")
  @PostMapping("/{id}/reset-password")
  public ApiResponse<Void> resetPassword(
      @PathVariable long id, @Valid @RequestBody ResetPasswordRequest request) {
    users.resetPassword(id, request.newPassword());
    return ApiResponse.ok();
  }
}
