package com.implmind.server.chat.controller;

import com.implmind.server.chat.dto.ConversationView;
import com.implmind.server.chat.dto.CreateConversationRequest;
import com.implmind.server.chat.dto.MessageView;
import com.implmind.server.chat.service.ConversationService;
import com.implmind.server.common.response.ApiResponse;
import com.implmind.server.common.response.PageResponse;
import com.implmind.server.security.AuthUser;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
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
@Tag(name = "会话与问答", description = "会话和消息是个人数据：只有主人能访问，别人的、不存在的、已删除的都是 40400（管理员也一样）。")
@RestController
@RequestMapping("/api/v1/conversations")
@Validated
public class ConversationController {

  private final ConversationService conversations;

  public ConversationController(ConversationService conversations) {
    this.conversations = conversations;
  }

  @Operation(
      summary = "新建会话",
      description = "`kbIds` 1–50 个，每个都要求调用者是该库成员；`title` 省略时用第一次提问的前 30 个字。检索范围在创建时固定，换范围请新建会话。")
  @PostMapping
  public ApiResponse<ConversationView> create(
      @AuthenticationPrincipal AuthUser user,
      @Valid @RequestBody CreateConversationRequest request) {
    return ApiResponse.ok(conversations.create(user, request));
  }

  @Operation(summary = "我的会话（分页，最近有活动的在前）")
  @GetMapping
  public ApiResponse<PageResponse<ConversationView>> list(
      @AuthenticationPrincipal AuthUser user,
      @RequestParam(defaultValue = "1") @Min(1) int page,
      @RequestParam(defaultValue = "20") @Min(1) @Max(100) int size) {
    return ApiResponse.ok(conversations.list(user, page, size));
  }

  @Operation(
      summary = "消息历史（分页，按时间升序）",
      description = "`citations` 是引用数组（与 SSE 的 `citations` 事件里的 `items` 相同），用户消息和失败的回答为 `null`。")
  @GetMapping("/{id}/messages")
  public ApiResponse<PageResponse<MessageView>> messages(
      @AuthenticationPrincipal AuthUser user,
      @PathVariable long id,
      @RequestParam(defaultValue = "1") @Min(1) int page,
      @RequestParam(defaultValue = "50") @Min(1) @Max(200) int size) {
    return ApiResponse.ok(conversations.messages(user, id, page, size));
  }

  @Operation(summary = "删除会话", description = "软删除，消息和反馈保留。")
  @DeleteMapping("/{id}")
  public ApiResponse<Void> delete(@AuthenticationPrincipal AuthUser user, @PathVariable long id) {
    conversations.delete(user, id);
    return ApiResponse.ok();
  }
}
