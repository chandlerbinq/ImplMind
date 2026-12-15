package com.implmind.server.kb.dto;

import com.implmind.server.kb.mapper.MemberRow;
import java.time.OffsetDateTime;

public record MemberView(
    String userId,
    String username,
    String displayName,
    String role,
    boolean enabled,
    OffsetDateTime createdAt) {

  public static MemberView of(MemberRow row) {
    return new MemberView(
        Long.toString(row.userId),
        row.username,
        row.displayName,
        row.role,
        Boolean.TRUE.equals(row.enabled),
        row.createdAt);
  }
}
