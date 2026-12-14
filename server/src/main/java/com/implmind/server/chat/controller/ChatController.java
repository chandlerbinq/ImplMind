package com.implmind.server.chat.controller;

import com.implmind.server.chat.dto.ChatRequest;
import com.implmind.server.chat.service.ChatService;
import com.implmind.server.chat.service.ChatSession;
import com.implmind.server.chat.service.SseSink;
import com.implmind.server.security.AuthUser;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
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
@RestController
@RequestMapping("/api/v1/conversations")
public class ChatController {

  private final ChatService chat;

  public ChatController(ChatService chat) {
    this.chat = chat;
  }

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

  /** 写 Servlet 响应。 */
  private static final class ServletSseSink implements SseSink {

    private final HttpServletResponse response;

    ServletSseSink(HttpServletResponse response) {
      this.response = response;
    }

    @Override
    public void start() throws IOException {
      response.setStatus(HttpServletResponse.SC_OK);
      response.setContentType("text/event-stream");
      response.setCharacterEncoding(StandardCharsets.UTF_8.name());
      response.setHeader("Cache-Control", "no-cache");
      // 告诉 nginx 不要缓冲这个响应，否则流式输出会被攒成一整块
      response.setHeader("X-Accel-Buffering", "no");
      response.flushBuffer();
    }

    @Override
    public void send(String event, String data) throws IOException {
      OutputStream out = response.getOutputStream();
      out.write(("event: " + event + "\ndata: " + data + "\n\n").getBytes(StandardCharsets.UTF_8));
      out.flush();
    }
  }
}
