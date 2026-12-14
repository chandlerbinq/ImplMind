package com.implmind.server.chat.service;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/**
 * 读取 SSE 流（{@code text/event-stream}），一次一个事件。
 *
 * <p>只实现用得到的部分：{@code event}、{@code data} 两个字段，{@code :} 开头的注释行和其他字段忽略，同一个事件的多行 {@code data}
 * 用换行连接，行以 {@code \n} 或 {@code \r\n} 结束（单独的 {@code \r} 不支持，Python 不会发）。没有 {@code event} 字段的事件名为
 * {@code message}。
 *
 * <p>流是内部服务产生的，但仍然限制单个事件的大小（各行内容的字节数之和，不含换行符）：对端出错时不能让一行没有结尾的数据把内存撑满。
 */
public final class SseEventReader {

  /** 一个事件。 */
  public record Event(String name, String data) {}

  static final String DEFAULT_EVENT = "message";

  private final InputStream in;
  private final int maxEventBytes;
  private final byte[] buffer = new byte[8192];
  private int position;
  private int limit;
  private final ByteArrayOutputStream line = new ByteArrayOutputStream();
  private boolean first = true;
  private int lastLineBytes;

  public SseEventReader(InputStream in, int maxEventBytes) {
    this.in = in;
    this.maxEventBytes = maxEventBytes;
  }

  /**
   * 下一个事件。流结束时返回 null；结束时还没有收到结尾空行的事件是不完整的，丢弃。
   *
   * @throws IOException 读取失败，或一个事件超过大小上限
   */
  public Event next() throws IOException {
    String name = null;
    StringBuilder data = null;
    int eventBytes = 0;
    while (true) {
      String text = readLine(maxEventBytes - eventBytes);
      if (text == null) {
        return null;
      }
      eventBytes += lastLineBytes;
      if (text.isEmpty()) {
        if (data != null) {
          // 去掉最后一行 data 后面多加的换行
          data.setLength(data.length() - 1);
          return new Event(name == null ? DEFAULT_EVENT : name, data.toString());
        }
        name = null; // 只有 event 字段、没有 data：不派发，重新开始
        continue;
      }
      int colon = text.indexOf(':');
      String field = colon < 0 ? text : text.substring(0, colon);
      String value = colon < 0 ? "" : text.substring(colon + 1);
      if (value.startsWith(" ")) {
        value = value.substring(1);
      }
      switch (field) {
        case "event" -> name = value;
        case "data" -> {
          if (data == null) {
            data = new StringBuilder();
          }
          data.append(value).append('\n');
        }
        default -> {
          // id、retry 和未知字段忽略；以 ":" 开头的注释行字段名为空，也落在这里
        }
      }
    }
  }

  /** 读一行（不含换行符）。流在读到换行之前结束返回 null。最多读取 {@code remaining} 个字节。 */
  private String readLine(int remaining) throws IOException {
    line.reset();
    while (true) {
      if (position == limit) {
        int n = in.read(buffer, 0, buffer.length);
        if (n < 0) {
          return null;
        }
        position = 0;
        limit = n;
        continue;
      }
      byte b = buffer[position++];
      if (b == '\n') {
        break;
      }
      if (line.size() >= remaining) {
        throw new IOException("SSE 事件超过大小上限");
      }
      line.write(b);
    }
    lastLineBytes = line.size();
    String text = line.toString(StandardCharsets.UTF_8);
    if (!text.isEmpty() && text.charAt(text.length() - 1) == '\r') {
      text = text.substring(0, text.length() - 1);
    }
    if (first) {
      first = false;
      if (!text.isEmpty() && text.charAt(0) == '\uFEFF') {
        text = text.substring(1);
      }
    }
    return text;
  }
}
