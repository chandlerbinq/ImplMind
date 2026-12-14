package com.implmind.server.kb.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.implmind.server.common.exception.BusinessException;
import com.implmind.server.common.exception.ErrorCode;
import com.implmind.server.kb.KbRole;
import com.implmind.server.kb.entity.KnowledgeBase;
import com.implmind.server.kb.mapper.KbMemberMapper;
import com.implmind.server.kb.mapper.KbRoleRow;
import com.implmind.server.kb.mapper.KnowledgeBaseMapper;
import com.implmind.server.security.AuthUser;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import org.springframework.stereotype.Service;

/**
 * 知识库的权限判断（ARCHITECTURE.md 7.4，约定见 ADR 0011）。
 *
 * <p>没有权限和不存在不区分：MEMBER 访问不存在的知识库也得到 40301，不暴露哪些 id 对应着知识库。
 */
@Service
public class KbAccessService {

  private final KnowledgeBaseMapper knowledgeBases;
  private final KbMemberMapper members;
  private final KbAccessCache cache;

  public KbAccessService(
      KnowledgeBaseMapper knowledgeBases, KbMemberMapper members, KbAccessCache cache) {
    this.knowledgeBases = knowledgeBases;
    this.members = members;
    this.cache = cache;
  }

  /** 该用户当前能访问的全部知识库及角色。ADMIN 是全部未删除的知识库，直接从数据库读，不走缓存。 */
  public Map<Long, KbRole> accessible(AuthUser user) {
    if (user.isAdmin()) {
      Map<Long, KbRole> all = new LinkedHashMap<>();
      knowledgeBases
          .selectList(
              Wrappers.<KnowledgeBase>lambdaQuery()
                  .select(KnowledgeBase::getId)
                  .orderByAsc(KnowledgeBase::getId))
          .forEach(kb -> all.put(kb.getId(), KbRole.MANAGER));
      return all;
    }
    long version = cache.version(user.id());
    Optional<Map<Long, KbRole>> cached = cache.get(user.id(), version);
    if (cached.isPresent()) {
      return cached.get();
    }
    Map<Long, KbRole> fresh = new LinkedHashMap<>();
    for (KbRoleRow row : members.findRolesByUser(user.id())) {
      fresh.put(row.kbId, KbRole.valueOf(row.role));
    }
    // 写回的是读之前拿到的版本：期间如果有变更，写进的就是已经没人读的旧键
    cache.put(user.id(), version, fresh);
    return fresh;
  }

  /** 要求用户至少是该库的成员（VIEWER 或 MANAGER）。 */
  public KbRole requireMember(AuthUser user, long kbId) {
    if (user.isAdmin()) {
      requireExists(kbId);
      return KbRole.MANAGER;
    }
    KbRole role = accessible(user).get(kbId);
    if (role == null) {
      throw new BusinessException(ErrorCode.KB_ACCESS_DENIED);
    }
    return role;
  }

  /** 要求用户能管理该库（MANAGER，ADMIN 也算）。 */
  public KbRole requireManager(AuthUser user, long kbId) {
    KbRole role = requireMember(user, kbId);
    if (!role.canManage()) {
      throw new BusinessException(ErrorCode.KB_ACCESS_DENIED);
    }
    return role;
  }

  /** 成员关系变化、知识库删除，在数据库事务提交之后调用。 */
  public void invalidate(Collection<Long> userIds) {
    userIds.forEach(cache::invalidate);
  }

  public void invalidate(long userId) {
    cache.invalidate(userId);
  }

  private void requireExists(long kbId) {
    if (knowledgeBases.selectById(kbId) == null) {
      throw new BusinessException(ErrorCode.KB_NOT_FOUND);
    }
  }
}
