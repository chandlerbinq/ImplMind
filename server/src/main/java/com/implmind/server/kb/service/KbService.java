package com.implmind.server.kb.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.implmind.server.common.exception.BusinessException;
import com.implmind.server.common.exception.ErrorCode;
import com.implmind.server.common.response.PageResponse;
import com.implmind.server.document.entity.IngestTask;
import com.implmind.server.document.mapper.IngestTaskMapper;
import com.implmind.server.kb.KbRole;
import com.implmind.server.kb.dto.CreateKbRequest;
import com.implmind.server.kb.dto.KbView;
import com.implmind.server.kb.dto.UpdateKbRequest;
import com.implmind.server.kb.entity.KnowledgeBase;
import com.implmind.server.kb.mapper.KbMemberMapper;
import com.implmind.server.kb.mapper.KnowledgeBaseMapper;
import com.implmind.server.security.AuthUser;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** 知识库（ARCHITECTURE.md 5.3，约定见 docs/adr/0011-knowledge-base-permissions.md）。 */
@Service
public class KbService {

  private static final Logger log = LoggerFactory.getLogger(KbService.class);

  private final KnowledgeBaseMapper knowledgeBases;
  private final KbMemberMapper members;
  private final IngestTaskMapper tasks;
  private final KbAccessService access;
  private final TransactionTemplate tx;

  public KbService(
      KnowledgeBaseMapper knowledgeBases,
      KbMemberMapper members,
      IngestTaskMapper tasks,
      KbAccessService access,
      PlatformTransactionManager txManager) {
    this.knowledgeBases = knowledgeBases;
    this.members = members;
    this.tasks = tasks;
    this.access = access;
    this.tx = new TransactionTemplate(txManager);
  }

  public PageResponse<KbView> list(AuthUser user, int page, int size) {
    Map<Long, KbRole> roles = access.accessible(user);
    LambdaQueryWrapper<KnowledgeBase> query =
        new LambdaQueryWrapper<KnowledgeBase>().orderByAsc(KnowledgeBase::getId);
    if (!user.isAdmin()) {
      if (roles.isEmpty()) {
        return new PageResponse<>(List.of(), 0, page, size);
      }
      query.in(KnowledgeBase::getId, roles.keySet());
    }
    Page<KnowledgeBase> result = knowledgeBases.selectPage(new Page<>(page, size), query);
    return PageResponse.of(
        result, kb -> KbView.of(kb, user.isAdmin() ? KbRole.MANAGER : roles.get(kb.getId())));
  }

  public KbView create(AuthUser admin, CreateKbRequest request) {
    KnowledgeBase kb = new KnowledgeBase();
    kb.setName(request.name().strip());
    kb.setDescription(blankToNull(request.description()));
    kb.setCustomerName(blankToNull(request.customerName()));
    kb.setCreatedBy(admin.id());
    knowledgeBases.insert(kb);
    log.info("创建知识库 kbId={}", kb.getId());
    return KbView.of(knowledgeBases.selectById(kb.getId()), KbRole.MANAGER);
  }

  public KbView update(AuthUser user, long id, UpdateKbRequest request) {
    KbRole role = access.requireManager(user, id);
    LambdaUpdateWrapper<KnowledgeBase> update =
        new LambdaUpdateWrapper<KnowledgeBase>().eq(KnowledgeBase::getId, id);
    boolean changed = false;
    if (request.name() != null) {
      update.set(KnowledgeBase::getName, request.name().strip());
      changed = true;
    }
    if (request.description() != null) {
      update.set(KnowledgeBase::getDescription, blankToNull(request.description()));
      changed = true;
    }
    if (request.customerName() != null) {
      update.set(KnowledgeBase::getCustomerName, blankToNull(request.customerName()));
      changed = true;
    }
    if (changed) {
      knowledgeBases.update(null, update);
      log.info("修改知识库 kbId={}", id);
    }
    KnowledgeBase kb = knowledgeBases.selectById(id);
    if (kb == null) {
      // 刚好被别人删除
      throw new BusinessException(ErrorCode.KB_NOT_FOUND);
    }
    return KbView.of(kb, role);
  }

  /** 软删除，并在同一个事务里写一条 delete_kb 任务（异步清理 chunk）。投递到 Stream 由第 4 步的投递和补偿任务负责。 */
  public void delete(long id) {
    List<Long> memberIds =
        tx.execute(status -> {
          List<Long> ids = members.findUserIdsByKb(id);
          // 软删除只更新还没删除的行：两个请求同时删除，只有一个能得到 1
          if (knowledgeBases.deleteById(id) == 0) {
            throw new BusinessException(ErrorCode.KB_NOT_FOUND);
          }
          IngestTask task = new IngestTask();
          task.setKbId(id);
          task.setAction("delete_kb");
          tasks.insert(task);
          return ids;
        });
    // 事务提交之后：这些人的权限里不应该再有这个库
    access.invalidate(memberIds);
    log.info("删除知识库 kbId={}", id);
  }

  private static String blankToNull(String value) {
    return value == null || value.isBlank() ? null : value.strip();
  }
}
