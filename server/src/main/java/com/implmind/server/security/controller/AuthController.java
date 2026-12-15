package com.implmind.server.security.controller;

import com.implmind.server.common.response.ApiResponse;
import com.implmind.server.security.AuthUser;
import com.implmind.server.security.dto.LoginRequest;
import com.implmind.server.security.dto.MeResponse;
import com.implmind.server.security.dto.RefreshRequest;
import com.implmind.server.security.dto.TokenResponse;
import com.implmind.server.security.service.AuthService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirements;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@Tag(name = "认证", description = "登录、刷新令牌、登出、当前用户。登录和刷新不需要令牌。")
@RestController
@RequestMapping("/api/v1/auth")
public class AuthController {

  private final AuthService auth;

  public AuthController(AuthService auth) {
    this.auth = auth;
  }

  @Operation(
      summary = "登录",
      description = "账号不存在、密码错误、账号被禁用统一返回 40103；连续失败 5 次锁定 15 分钟，锁定期间返回 42900。")
  @SecurityRequirements
  @PostMapping("/login")
  public ApiResponse<TokenResponse> login(@Valid @RequestBody LoginRequest request) {
    return ApiResponse.ok(auth.login(request.username(), request.password()));
  }

  @Operation(summary = "刷新令牌", description = "换一对新令牌，旧的 refreshToken 同时作废（轮换）；无效或已用过的返回 40101。")
  @SecurityRequirements
  @PostMapping("/refresh")
  public ApiResponse<TokenResponse> refresh(@Valid @RequestBody RefreshRequest request) {
    return ApiResponse.ok(auth.refresh(request.refreshToken()));
  }

  @Operation(
      summary = "登出",
      description = "作废 refreshToken。已签发的 accessToken 到期前仍然有效。重复登出、无效的令牌也返回成功。")
  @PostMapping("/logout")
  public ApiResponse<Void> logout(
      @AuthenticationPrincipal AuthUser user, @Valid @RequestBody RefreshRequest request) {
    auth.logout(user.id(), request.refreshToken());
    return ApiResponse.ok();
  }

  @Operation(summary = "当前用户信息")
  @GetMapping("/me")
  public ApiResponse<MeResponse> me(@AuthenticationPrincipal AuthUser user) {
    return ApiResponse.ok(MeResponse.of(user));
  }
}
