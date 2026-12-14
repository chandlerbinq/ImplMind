package com.implmind.server.chat.service;

import com.implmind.server.chat.entity.Message;
import java.util.ArrayList;
import java.util.List;

/**
 * 从会话的消息里选出传给 Python 的 {@code history}（ADR 0013）。
 *
 * <p>只取"一问一答"：{@code user} 消息后面紧跟一条 {@code status = OK} 的 {@code assistant} 消息，且两条都不是空白（Python 对空白的
 * content 返回 422）。失败的轮次、被中断或进程崩溃留下的孤立提问都不进入历史。取最后 3 对。
 */
final class ChatHistory {

  /** 最近 3 轮（ARCHITECTURE.md 5.4）。 */
  static final int MAX_PAIRS = 3;

  /** 读取多少条最近的消息来配对；失败的轮次多到把这些占满时，历史会比 3 对短，这没有问题。 */
  static final int FETCH_LIMIT = 30;

  /** Python 对单条历史 content 的上限（ai/app/api/chat.py）。 */
  static final int MAX_CHARS = 20000;

  private ChatHistory() {}

  /**
   * @param ascending 按时间升序的消息
   */
  static List<HistoryItem> select(List<Message> ascending) {
    List<List<HistoryItem>> pairs = new ArrayList<>();
    Message pendingQuestion = null;
    for (Message message : ascending) {
      if (Message.ROLE_USER.equals(message.getRole())) {
        // 前一个还没等到回答的提问就此作废
        pendingQuestion = message;
      } else if (Message.ROLE_ASSISTANT.equals(message.getRole())) {
        if (pendingQuestion != null
            && Message.STATUS_OK.equals(message.getStatus())
            && !isBlank(pendingQuestion.getContent())
            && !isBlank(message.getContent())) {
          pairs.add(
              List.of(
                  new HistoryItem(Message.ROLE_USER, truncate(pendingQuestion.getContent())),
                  new HistoryItem(Message.ROLE_ASSISTANT, truncate(message.getContent()))));
        }
        pendingQuestion = null;
      }
    }
    List<HistoryItem> history = new ArrayList<>();
    for (List<HistoryItem> pair :
        pairs.subList(Math.max(0, pairs.size() - MAX_PAIRS), pairs.size())) {
      history.addAll(pair);
    }
    return history;
  }

  private static boolean isBlank(String text) {
    return text == null || text.isBlank();
  }

  /** 按 Unicode 字符截断（Python 数的是字符数，不是 UTF-16 单元）。 */
  static String truncate(String text) {
    if (text.length() <= MAX_CHARS || text.codePointCount(0, text.length()) <= MAX_CHARS) {
      return text;
    }
    return text.substring(0, text.offsetByCodePoints(0, MAX_CHARS));
  }
}
