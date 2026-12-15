package com.implmind.server.chat.service;

import java.util.List;

/**
 * 通过了全部预检、提问已经保存的一次问答，持有会话并发锁。必须关闭（try-with-resources），关闭即释放锁。
 *
 * @param traceId 创建时请求线程里的 traceId，透传给 Python
 */
public final class ChatSession implements AutoCloseable {

  final long conversationId;
  final String query;
  final List<Long> kbIds;
  final List<HistoryItem> history;
  final String traceId;
  private final ChatLock.Lease lease;

  ChatSession(
      long conversationId,
      String query,
      List<Long> kbIds,
      List<HistoryItem> history,
      String traceId,
      ChatLock.Lease lease) {
    this.conversationId = conversationId;
    this.query = query;
    this.kbIds = kbIds;
    this.history = history;
    this.traceId = traceId;
    this.lease = lease;
  }

  @Override
  public void close() {
    lease.close();
  }
}
