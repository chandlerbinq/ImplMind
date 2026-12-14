package com.implmind.server.user.dto;

import com.implmind.server.security.ValidPassword;
import jakarta.validation.constraints.NotNull;

public record ResetPasswordRequest(@NotNull @ValidPassword String newPassword) {

  @Override
  public String toString() {
    return "ResetPasswordRequest{newPassword=***}";
  }
}
