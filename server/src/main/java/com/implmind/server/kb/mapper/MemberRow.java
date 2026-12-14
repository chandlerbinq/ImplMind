package com.implmind.server.kb.mapper;

import java.time.OffsetDateTime;

/** 成员列表的一行：成员关系加上用户的基本信息。 */
public class MemberRow {
  public Long userId;
  public String username;
  public String displayName;
  public Boolean enabled;
  public String role;
  public OffsetDateTime createdAt;
}
