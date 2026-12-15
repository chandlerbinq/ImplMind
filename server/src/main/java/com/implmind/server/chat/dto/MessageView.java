package com.implmind.server.chat.dto;

import com.implmind.server.chat.entity.Message;
import java.time.OffsetDateTime;
import tools.jackson.databind.JsonNode;

/**
 * 消息视图。不含 token 用量（统计用，ADR 0013）。
 *
 * @param citations {@code items} 数组；用户消息和失败的回答为 null
 */
public record MessageView(
    String id,
    String role,
    String content,
    JsonNode citations,
    String status,
    Integer latencyMs,
    OffsetDateTime createdAt) {

  public static MessageView of(Message m) {
    return new MessageView(
        Long.toString(m.getId()),
        m.getRole(),
        m.getContent(),
        m.getCitations(),
        m.getStatus(),
        m.getLatencyMs(),
        m.getCreatedAt());
  }
}
