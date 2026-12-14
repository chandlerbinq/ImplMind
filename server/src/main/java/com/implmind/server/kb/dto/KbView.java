package com.implmind.server.kb.dto;

import com.implmind.server.kb.KbRole;
import com.implmind.server.kb.entity.KnowledgeBase;
import java.time.OffsetDateTime;

/**
 * @param role 当前用户在该库里的角色（ADMIN 显示 MANAGER）
 */
public record KbView(
    String id,
    String name,
    String description,
    String customerName,
    String role,
    String createdBy,
    OffsetDateTime createdAt) {

  public static KbView of(KnowledgeBase kb, KbRole role) {
    return new KbView(
        Long.toString(kb.getId()),
        kb.getName(),
        kb.getDescription(),
        kb.getCustomerName(),
        role.name(),
        Long.toString(kb.getCreatedBy()),
        kb.getCreatedAt());
  }
}
