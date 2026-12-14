package com.implmind.server.chat.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.WriteListener;
import jakarta.servlet.http.HttpServletResponse;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

/** SSE 写出：响应头要立刻提交，每个事件写完要立刻 flush。MockMvc 的响应只是把内容攒进内存，看不出有没有 flush，所以在这里直接检查对 Servlet 响应的调用。 */
class ServletSseSinkTest {

  /** 记录每次 flush 时累计写出了多少字节。 */
  private static final class RecordingStream extends ServletOutputStream {
    final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    final List<Integer> flushedAt = new ArrayList<>();
    IOException failWith;

    @Override
    public void write(int b) throws IOException {
      if (failWith != null) {
        throw failWith;
      }
      bytes.write(b);
    }

    @Override
    public void flush() throws IOException {
      if (failWith != null) {
        throw failWith;
      }
      flushedAt.add(bytes.size());
    }

    @Override
    public boolean isReady() {
      return true;
    }

    @Override
    public void setWriteListener(WriteListener listener) {}
  }

  private HttpServletResponse response;
  private RecordingStream stream;
  private ServletSseSink sink;

  @BeforeEach
  void setUp() throws IOException {
    response = mock(HttpServletResponse.class);
    stream = new RecordingStream();
    when(response.getOutputStream()).thenReturn(stream);
    sink = new ServletSseSink(response);
  }

  @Test
  void startSetsTheEventStreamHeadersAndCommitsThemRightAway() throws IOException {
    sink.start();

    InOrder order = inOrder(response);
    order.verify(response).setStatus(200);
    order.verify(response).setContentType("text/event-stream");
    order.verify(response).setCharacterEncoding("UTF-8");
    order.verify(response).setHeader("Cache-Control", "no-cache");
    order.verify(response).setHeader("X-Accel-Buffering", "no");
    // 提交在所有头设置之后；等第一个 token 的这几秒里，前端和 nginx 就知道连接是活的
    order.verify(response).flushBuffer();
  }

  @Test
  void eachEventIsWrittenInTheSseFormatAndFlushedImmediately() throws IOException {
    sink.send("token", "{\"text\":\"中文😀\"}");
    int afterFirst = stream.bytes.size();
    sink.send("done", "{\"latencyMs\":5}");

    assertThat(stream.bytes.toString(StandardCharsets.UTF_8))
        .isEqualTo(
            "event: token\ndata: {\"text\":\"中文😀\"}\n\n"
                + "event: done\ndata: {\"latencyMs\":5}\n\n");
    // 每个事件写完就 flush 了一次，而不是攒到最后
    assertThat(stream.flushedAt).hasSize(2);
    assertThat(stream.flushedAt.get(0)).isEqualTo(afterFirst);
    assertThat(stream.flushedAt.get(1)).isEqualTo(stream.bytes.size());
  }

  @Test
  void aWriteFailureReachesTheCaller() {
    stream.failWith = new IOException("Broken pipe");

    assertThatThrownBy(() -> sink.send("token", "{}"))
        .isInstanceOf(IOException.class)
        .hasMessage("Broken pipe");
  }

  @Test
  void aFailureToCommitTheHeadersReachesTheCaller() throws IOException {
    org.mockito.Mockito.doThrow(new IOException("连接已断开")).when(response).flushBuffer();

    assertThatThrownBy(() -> sink.start()).isInstanceOf(IOException.class);
    verify(response).setHeader("X-Accel-Buffering", "no");
  }
}
