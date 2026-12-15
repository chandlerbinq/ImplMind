package com.implmind.server.user.dto;

import com.implmind.server.common.validation.CleanText;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/** 部分更新：{@code null} 表示不改。{@code email} 传空串表示清除。 */
public record UpdateUserRequest(
    @Size(max = 100) @Pattern(regexp = ".*\\S.*", message = "不能为空") @CleanText String displayName,
    @Size(max = 255) @Email @CleanText String email,
    @Pattern(regexp = "ADMIN|MEMBER", message = "必须是 ADMIN 或 MEMBER") String systemRole,
    Boolean enabled) {}
