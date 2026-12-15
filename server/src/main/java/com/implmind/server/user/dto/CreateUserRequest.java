package com.implmind.server.user.dto;

import com.implmind.server.common.validation.CleanText;
import com.implmind.server.security.ValidPassword;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/** 规则和原因见 docs/adr/0010-user-management.md。 */
public record CreateUserRequest(
    @NotBlank @Size(max = 64) @Pattern(regexp = "[A-Za-z0-9_.@-]*", message = "只能包含字母、数字和 _ . @ -")
        String username,
    @NotNull @ValidPassword String password,
    @NotBlank @Size(max = 100) @CleanText String displayName,
    @Size(max = 255) @Email @CleanText String email,
    @NotNull @Pattern(regexp = "ADMIN|MEMBER", message = "必须是 ADMIN 或 MEMBER") String systemRole) {

  /** 密码不出现在日志和异常消息里。 */
  @Override
  public String toString() {
    return "CreateUserRequest{username=" + username + ", systemRole=" + systemRole + "}";
  }
}
