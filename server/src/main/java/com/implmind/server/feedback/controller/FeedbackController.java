package com.implmind.server.feedback.controller;

import com.implmind.server.common.response.ApiResponse;
import com.implmind.server.feedback.dto.FeedbackRequest;
import com.implmind.server.feedback.dto.FeedbackView;
import com.implmind.server.feedback.service.FeedbackService;
import com.implmind.server.security.AuthUser;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** 对回答的反馈。 */
@Tag(name = "反馈")
@RestController
@RequestMapping("/api/v1/messages")
public class FeedbackController {

  private final FeedbackService feedback;

  public FeedbackController(FeedbackService feedback) {
    this.feedback = feedback;
  }

  @Operation(
      summary = "对回答点赞或点踩",
      description =
          "`rating` 只能是 1 或 -1。只能评价自己会话里已完成的助手消息（别人的、不存在的 40400；用户消息或失败的回答 40001）。同一条消息再次提交是更新。")
  @PostMapping("/{id}/feedback")
  public ApiResponse<FeedbackView> submit(
      @AuthenticationPrincipal AuthUser user,
      @PathVariable long id,
      @Valid @RequestBody FeedbackRequest request) {
    return ApiResponse.ok(feedback.submit(user, id, request));
  }
}
