package com.implmind.server.security.controller;

import com.implmind.server.common.response.ApiResponse;
import com.implmind.server.security.AuthUser;
import com.implmind.server.security.dto.LoginRequest;
import com.implmind.server.security.dto.MeResponse;
import com.implmind.server.security.dto.RefreshRequest;
import com.implmind.server.security.dto.TokenResponse;
import com.implmind.server.security.service.AuthService;
import jakarta.validation.Valid;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/auth")
public class AuthController {

  private final AuthService auth;

  public AuthController(AuthService auth) {
    this.auth = auth;
  }

  @PostMapping("/login")
  public ApiResponse<TokenResponse> login(@Valid @RequestBody LoginRequest request) {
    return ApiResponse.ok(auth.login(request.username(), request.password()));
  }

  @PostMapping("/refresh")
  public ApiResponse<TokenResponse> refresh(@Valid @RequestBody RefreshRequest request) {
    return ApiResponse.ok(auth.refresh(request.refreshToken()));
  }

  @PostMapping("/logout")
  public ApiResponse<Void> logout(
      @AuthenticationPrincipal AuthUser user, @Valid @RequestBody RefreshRequest request) {
    auth.logout(user.id(), request.refreshToken());
    return ApiResponse.ok();
  }

  @GetMapping("/me")
  public ApiResponse<MeResponse> me(@AuthenticationPrincipal AuthUser user) {
    return ApiResponse.ok(MeResponse.of(user));
  }
}
