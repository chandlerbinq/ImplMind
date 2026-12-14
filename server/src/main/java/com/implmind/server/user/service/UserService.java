package com.implmind.server.user.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.implmind.server.common.exception.BusinessException;
import com.implmind.server.common.exception.ErrorCode;
import com.implmind.server.common.response.PageResponse;
import com.implmind.server.security.service.LoginAttemptLimiter;
import com.implmind.server.security.service.RefreshTokenStore;
import com.implmind.server.user.dto.CreateUserRequest;
import com.implmind.server.user.dto.UpdateUserRequest;
import com.implmind.server.user.dto.UserView;
import com.implmind.server.user.entity.SysUser;
import com.implmind.server.user.mapper.SysUserMapper;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** 用户管理（ARCHITECTURE.md 5.3，约定见 docs/adr/0010-user-management.md）。 */
@Service
public class UserService {

  private static final Logger log = LoggerFactory.getLogger(UserService.class);

  private final SysUserMapper users;
  private final PasswordEncoder encoder;
  private final RefreshTokenStore refreshTokens;
  private final LoginAttemptLimiter limiter;
  private final TransactionTemplate tx;

  public UserService(
      SysUserMapper users,
      PasswordEncoder encoder,
      RefreshTokenStore refreshTokens,
      LoginAttemptLimiter limiter,
      PlatformTransactionManager txManager) {
    this.users = users;
    this.encoder = encoder;
    this.refreshTokens = refreshTokens;
    this.limiter = limiter;
    this.tx = new TransactionTemplate(txManager);
  }

  public PageResponse<UserView> list(int page, int size) {
    Page<SysUser> result =
        users.selectPage(
            new Page<>(page, size), new LambdaQueryWrapper<SysUser>().orderByAsc(SysUser::getId));
    return PageResponse.of(result, UserView::of);
  }

  public UserView create(CreateUserRequest request) {
    SysUser user = new SysUser();
    user.setUsername(request.username());
    user.setPasswordHash(encoder.encode(request.password()));
    user.setDisplayName(request.displayName().strip());
    user.setEmail(normalizeEmail(request.email()));
    user.setSystemRole(request.systemRole());
    try {
      users.insert(user);
    } catch (DuplicateKeyException e) {
      // 先查再插挡不住并发：两个请求同时创建同名用户，由数据库的唯一约束裁决
      throw new BusinessException(ErrorCode.USERNAME_TAKEN);
    }
    log.info("创建用户 userId={} role={}", user.getId(), user.getSystemRole());
    return UserView.of(users.selectById(user.getId()));
  }

  public UserView update(long id, UpdateUserRequest request) {
    UserView view = tx.execute(status -> updateInTransaction(id, request));
    if (Boolean.FALSE.equals(request.enabled())) {
      // 事务提交之后再作废：回滚了就不该作废
      refreshTokens.revokeAll(id);
    }
    return view;
  }

  public void resetPassword(long id, String newPassword) {
    SysUser user = users.selectById(id);
    if (user == null) {
      throw notFound();
    }
    users.update(
        null,
        new LambdaUpdateWrapper<SysUser>()
            .eq(SysUser::getId, id)
            .set(SysUser::getPasswordHash, encoder.encode(newPassword)));
    refreshTokens.revokeAll(id);
    // 管理员重置密码，常常就是为了帮被锁住的用户恢复
    limiter.clear(user.getUsername());
    log.info("重置密码 userId={}", id);
  }

  private UserView updateInTransaction(long id, UpdateUserRequest request) {
    // 先锁住全部已启用的管理员：两个管理员同时互相降级时，第二个事务在这里等第一个提交，
    // 然后看到最新的结果，不会各自检查通过、最后一个管理员都不剩（ADR 0010）
    List<Long> enabledAdmins = users.lockEnabledAdminIds();
    SysUser user = users.selectById(id);
    if (user == null) {
      throw notFound();
    }
    boolean wasEnabledAdmin =
        Boolean.TRUE.equals(user.getEnabled()) && isAdmin(user.getSystemRole());
    String newRole = request.systemRole() != null ? request.systemRole() : user.getSystemRole();
    boolean newEnabled = request.enabled() != null ? request.enabled() : user.getEnabled();
    boolean willBeEnabledAdmin = newEnabled && isAdmin(newRole);
    if (wasEnabledAdmin && !willBeEnabledAdmin && enabledAdmins.size() <= 1) {
      throw new BusinessException(ErrorCode.LAST_ADMIN);
    }

    LambdaUpdateWrapper<SysUser> update = new LambdaUpdateWrapper<SysUser>().eq(SysUser::getId, id);
    boolean changed = false;
    if (request.displayName() != null) {
      update.set(SysUser::getDisplayName, request.displayName().strip());
      changed = true;
    }
    if (request.email() != null) {
      update.set(SysUser::getEmail, normalizeEmail(request.email()));
      changed = true;
    }
    if (request.systemRole() != null) {
      update.set(SysUser::getSystemRole, request.systemRole());
      changed = true;
    }
    if (request.enabled() != null) {
      update.set(SysUser::getEnabled, request.enabled());
      changed = true;
    }
    if (changed) {
      users.update(null, update);
      log.info("修改用户 userId={}", id);
    }
    return UserView.of(users.selectById(id));
  }

  private static boolean isAdmin(String role) {
    return "ADMIN".equals(role);
  }

  private static String normalizeEmail(String email) {
    // 只有空串会走到这里变成 null：只含空白的邮箱过不了 @Email 校验
    return email == null || email.isEmpty() ? null : email;
  }

  private static BusinessException notFound() {
    return new BusinessException(ErrorCode.NOT_FOUND, "用户不存在");
  }
}
