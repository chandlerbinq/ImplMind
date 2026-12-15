package com.implmind.server.chat.dto;

import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import java.util.List;

/**
 * 新建会话。{@code kbIds} 的元素在 JSON 里可以是数字或字符串（ID 对外以字符串返回，前端原样传回）。
 *
 * @param title 可省略；省略时用第一次提问的前 30 个字
 */
public record CreateConversationRequest(
    @Size(max = 200, message = "标题最多 200 个字符") String title,
    @NotEmpty @Size(max = 50, message = "最多选择 50 个知识库") List<@NotNull @Positive Long> kbIds) {}
