package com.implmind.server.chat.service;

import java.io.IOException;

/** 向前端写 SSE 的出口。生产环境写 Servlet 响应；测试里可以换成会失败的实现，模拟前端中途断开。 */
public interface SseSink {

  /** 提交响应头，开始流式输出。 */
  void start() throws IOException;

  /**
   * 发送一个事件并立刻 flush。
   *
   * @param data 单行 JSON
   * @throws IOException 前端已经断开
   */
  void send(String event, String data) throws IOException;
}
