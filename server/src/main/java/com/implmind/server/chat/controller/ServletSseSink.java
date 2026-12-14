package com.implmind.server.chat.controller;

import com.implmind.server.chat.service.SseSink;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

/**
 * 把 SSE 事件写进 Servlet 响应。{@link #start()} 立刻提交响应头（等第一个 token 的几秒里，前端和 nginx 就知道连接是活的）， {@link #send}
 * 每个事件写完立刻 flush（不 flush 的话事件会攒在缓冲区里，前端看到的是一整块而不是流式输出）。
 */
final class ServletSseSink implements SseSink {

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
