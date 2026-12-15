package com.implmind.server.chat.controller;

import com.implmind.server.chat.dto.ChatRequest;
import com.implmind.server.chat.service.ChatService;
import com.implmind.server.chat.service.ChatSession;
import com.implmind.server.security.AuthUser;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import java.io.IOException;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 提问（SSE）。在请求线程（虚拟线程）里阻塞转发，不用 SseEmitter：没有异步派发，traceId 和安全上下文一直在（ADR 0013）。
 *
 * <p>预检失败时方法抛出异常，由全局异常处理返回 JSON；预检通过后响应头一提交，所有失败都以 SSE 的 {@code error} 事件返回。
 */
@Tag(name = "会话与问答")
@RestController
@RequestMapping("/api/v1/conversations")
public class ChatController {

  private static final String CHAT_DESCRIPTION =
      """
      返回 `text/event-stream`。响应头一提交之后，所有失败都以 `error` 事件返回，HTTP 状态码仍是 200；\
      之前的失败返回普通的 JSON 错误（40001、40400、40301、42900、40905）。

      事件（每个事件一行 `event:`、一行 `data:`（JSON））：
      - `token`：`{"text": "…"}`，回答的一段文字，逐个到达。
      - `citations`：`{"items": [{"index", "chunkId", "docId", "docName", "pageNo", "headingPath", "content"}]}`，\
      在全部 `token` 之后、`done` 之前；没有引用时 `items` 为空数组。
      - `done`：`{"messageId": "…", "usage": {"promptTokens", "completionTokens"}, "latencyMs"}`，\
      `messageId` 是已经保存的助手消息。
      - `error`：`{"code": 50001, "message": "…"}`，之后不再有 `citations` 和 `done`。

      首个事件超过 15 秒、整个回答超过 60 秒按失败处理（50002）。每用户每分钟最多 20 次；同一会话同时只处理一个提问。
      """;

  private final ChatService chat;

  public ChatController(ChatService chat) {
    this.chat = chat;
  }

  @Operation(
      summary = "提问（SSE 流式回答）",
      description = CHAT_DESCRIPTION,
      responses =
          @ApiResponse(
              responseCode = "200",
              description = "事件流（text/event-stream）",
              content =
                  @Content(mediaType = "text/event-stream", schema = @Schema(type = "string"))))
  @PostMapping("/{id}/chat")
  public void chat(
      @AuthenticationPrincipal AuthUser user,
      @PathVariable long id,
      @Valid @RequestBody ChatRequest request,
      HttpServletResponse response)
      throws IOException {
    try (ChatSession session = chat.prepare(user, id, request.query())) {
      chat.stream(session, new ServletSseSink(response));
    }
  }
}
