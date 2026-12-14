package com.implmind.server.chat.controller;

import com.implmind.server.chat.dto.ConversationView;
import com.implmind.server.chat.dto.CreateConversationRequest;
import com.implmind.server.chat.dto.MessageView;
import com.implmind.server.chat.service.ConversationService;
import com.implmind.server.common.response.ApiResponse;
import com.implmind.server.common.response.PageResponse;
import com.implmind.server.security.AuthUser;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 会话和消息历史（ARCHITECTURE.md 5.3）。 */
@RestController
@RequestMapping("/api/v1/conversations")
@Validated
public class ConversationController {

  private final ConversationService conversations;

  public ConversationController(ConversationService conversations) {
    this.conversations = conversations;
  }

  @PostMapping
  public ApiResponse<ConversationView> create(
      @AuthenticationPrincipal AuthUser user,
      @Valid @RequestBody CreateConversationRequest request) {
    return ApiResponse.ok(conversations.create(user, request));
  }

  @GetMapping
  public ApiResponse<PageResponse<ConversationView>> list(
      @AuthenticationPrincipal AuthUser user,
      @RequestParam(defaultValue = "1") @Min(1) int page,
      @RequestParam(defaultValue = "20") @Min(1) @Max(100) int size) {
    return ApiResponse.ok(conversations.list(user, page, size));
  }

  @GetMapping("/{id}/messages")
  public ApiResponse<PageResponse<MessageView>> messages(
      @AuthenticationPrincipal AuthUser user,
      @PathVariable long id,
      @RequestParam(defaultValue = "1") @Min(1) int page,
      @RequestParam(defaultValue = "50") @Min(1) @Max(200) int size) {
    return ApiResponse.ok(conversations.messages(user, id, page, size));
  }

  @DeleteMapping("/{id}")
  public ApiResponse<Void> delete(@AuthenticationPrincipal AuthUser user, @PathVariable long id) {
    conversations.delete(user, id);
    return ApiResponse.ok();
  }
}
