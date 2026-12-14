package com.implmind.server.chat.service;

import java.util.List;

/** {@code POST /internal/chat} 的请求体（ARCHITECTURE.md 5.4）。字段名与 Python 一致，多一个少一个都会被 422 拒绝。 */
public record AiChatRequest(String query, List<Long> kbIds, List<HistoryItem> history) {}
