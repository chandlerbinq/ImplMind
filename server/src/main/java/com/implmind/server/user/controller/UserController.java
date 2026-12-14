package com.implmind.server.user.controller;

import com.implmind.server.common.response.ApiResponse;
import com.implmind.server.common.response.PageResponse;
import com.implmind.server.user.dto.CreateUserRequest;
import com.implmind.server.user.dto.ResetPasswordRequest;
import com.implmind.server.user.dto.UpdateUserRequest;
import com.implmind.server.user.dto.UserView;
import com.implmind.server.user.service.UserService;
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
@RestController
@RequestMapping("/api/v1/users")
@Validated
public class UserController {

  private final UserService users;

  public UserController(UserService users) {
    this.users = users;
  }

  @GetMapping
  public ApiResponse<PageResponse<UserView>> list(
      @RequestParam(defaultValue = "1") @Min(1) int page,
      @RequestParam(defaultValue = "20") @Min(1) @Max(100) int size) {
    return ApiResponse.ok(users.list(page, size));
  }

  @PostMapping
  public ApiResponse<UserView> create(@Valid @RequestBody CreateUserRequest request) {
    return ApiResponse.ok(users.create(request));
  }

  @PutMapping("/{id}")
  public ApiResponse<UserView> update(
      @PathVariable long id, @Valid @RequestBody UpdateUserRequest request) {
    return ApiResponse.ok(users.update(id, request));
  }

  @PostMapping("/{id}/reset-password")
  public ApiResponse<Void> resetPassword(
      @PathVariable long id, @Valid @RequestBody ResetPasswordRequest request) {
    users.resetPassword(id, request.newPassword());
    return ApiResponse.ok();
  }
}
