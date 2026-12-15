package com.implmind.server.kb.service;

import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.implmind.server.common.exception.BusinessException;
import com.implmind.server.common.exception.ErrorCode;
import com.implmind.server.common.response.PageResponse;
import com.implmind.server.kb.dto.MemberView;
import com.implmind.server.kb.mapper.KbMemberMapper;
import com.implmind.server.kb.mapper.MemberRow;
import com.implmind.server.security.AuthUser;
import com.implmind.server.user.mapper.SysUserMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/** 知识库成员（ARCHITECTURE.md 5.3，约定见 docs/adr/0011-knowledge-base-permissions.md）。 */
@Service
public class KbMemberService {

  private static final Logger log = LoggerFactory.getLogger(KbMemberService.class);

  private final KbMemberMapper members;
  private final SysUserMapper users;
  private final KbAccessService access;

  public KbMemberService(KbMemberMapper members, SysUserMapper users, KbAccessService access) {
    this.members = members;
    this.users = users;
    this.access = access;
  }

  public PageResponse<MemberView> list(AuthUser actor, long kbId, int page, int size) {
    access.requireManager(actor, kbId);
    Page<MemberRow> result = new Page<>(page, size);
    members.pageByKb(result, kbId);
    return PageResponse.of(result, MemberView::of);
  }

  /** 设置成员角色：已是成员就更新角色。 */
  public MemberView set(AuthUser actor, long kbId, long userId, String role) {
    access.requireManager(actor, kbId);
    if (users.selectById(userId) == null) {
      throw new BusinessException(ErrorCode.NOT_FOUND, "用户不存在");
    }
    members.upsert(kbId, userId, role);
    // 数据库语句已提交（没有外层事务）：之后才让缓存失效
    access.invalidate(userId);
    log.info("设置成员 kbId={} userId={} role={}", kbId, userId, role);
    return MemberView.of(members.findOne(kbId, userId));
  }

  public void remove(AuthUser actor, long kbId, long userId) {
    access.requireManager(actor, kbId);
    if (members.delete(kbId, userId) == 0) {
      throw new BusinessException(ErrorCode.NOT_FOUND, "该用户不是此知识库的成员");
    }
    access.invalidate(userId);
    log.info("移除成员 kbId={} userId={}", kbId, userId);
  }
}
