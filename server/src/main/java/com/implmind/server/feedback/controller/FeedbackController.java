package com.implmind.server.feedback.controller;

import com.implmind.server.common.response.ApiResponse;
import com.implmind.server.feedback.dto.FeedbackRequest;
import com.implmind.server.feedback.dto.FeedbackView;
import com.implmind.server.feedback.service.FeedbackService;
import com.implmind.server.security.AuthUser;
import jakarta.validation.Valid;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** 对回答的反馈。 */
@RestController
@RequestMapping("/api/v1/messages")
public class FeedbackController {

  private final FeedbackService feedback;

  public FeedbackController(FeedbackService feedback) {
    this.feedback = feedback;
  }

  @PostMapping("/{id}/feedback")
  public ApiResponse<FeedbackView> submit(
      @AuthenticationPrincipal AuthUser user,
      @PathVariable long id,
      @Valid @RequestBody FeedbackRequest request) {
    return ApiResponse.ok(feedback.submit(user, id, request));
  }
}
