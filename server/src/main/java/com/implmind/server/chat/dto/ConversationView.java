package com.implmind.server.chat.dto;

import com.implmind.server.chat.entity.Conversation;
import java.time.OffsetDateTime;
import java.util.List;

public record ConversationView(
    String id,
    String title,
    List<String> kbIds,
    OffsetDateTime createdAt,
    OffsetDateTime updatedAt) {

  public static ConversationView of(Conversation c) {
    return new ConversationView(
        Long.toString(c.getId()),
        c.getTitle(),
        c.getKbIds().stream().map(String::valueOf).toList(),
        c.getCreatedAt(),
        c.getUpdatedAt());
  }
}
