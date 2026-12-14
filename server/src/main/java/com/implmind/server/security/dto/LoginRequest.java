package com.implmind.server.security.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/** 长度上限挡住超大的输入，不是密码规则（密码规则见 PasswordPolicy）。 */
public record LoginRequest(
    @NotBlank @Size(max = 64) String username, @NotBlank @Size(max = 256) String password) {

  /** 密码不出现在日志和异常消息里。 */
  @Override
  public String toString() {
    return "LoginRequest{username=" + username + ", password=***}";
  }
}
