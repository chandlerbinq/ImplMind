package com.implmind.server.kb.dto;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;

/** userId 在 JSON 里可以是数字或字符串（ID 对外以字符串返回，前端原样传回）。 */
public record SetMemberRequest(
    @NotNull @Positive Long userId,
    @NotNull @Pattern(regexp = "MANAGER|VIEWER", message = "必须是 MANAGER 或 VIEWER") String role) {}
