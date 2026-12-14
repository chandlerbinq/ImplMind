package com.implmind.server.feedback.dto;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

/**
 * 反馈。{@code rating} 只能是 1（赞）或 -1（踩），这个取值检查在服务里做。
 *
 * @param comment 可省略，最多 1000 个字符
 */
public record FeedbackRequest(
    @NotNull Integer rating, @Size(max = 1000, message = "评论最多 1000 个字符") String comment) {}
