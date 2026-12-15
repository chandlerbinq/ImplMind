package com.implmind.server.kb;

/** 用户在某个知识库里的角色（ARCHITECTURE.md 7.4）。ADMIN 在每个库里等同 MANAGER。 */
public enum KbRole {
  /** 只能问答。 */
  VIEWER,
  /** 管理文档和成员，也能问答。 */
  MANAGER;

  public boolean canManage() {
    return this == MANAGER;
  }
}
