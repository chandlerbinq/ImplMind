package com.implmind.server.kb.dto;

import com.implmind.server.common.validation.CleanText;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/** 部分更新：{@code null} 表示不改，{@code description}、{@code customerName} 传空串表示清除。 */
public record UpdateKbRequest(
    @Size(max = 100) @Pattern(regexp = ".*\\S.*", message = "不能为空") @CleanText String name,
    @Size(max = 2000) @CleanText String description,
    @Size(max = 100) @CleanText String customerName) {}
