package com.implmind.server.security.service;

import com.implmind.server.common.exception.BusinessException;
import com.implmind.server.common.exception.ErrorCode;
import com.implmind.server.common.text.TextChecks;
import com.implmind.server.security.PasswordPolicy;
import com.implmind.server.security.dto.TokenResponse;
import com.implmind.server.user.entity.SysUser;
import com.implmind.server.user.mapper.SysUserMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

/** 登录、刷新、登出（ARCHITECTURE.md 5.3、第 8 节，取舍见 ADR 0009）。 */
@Service
public class AuthService {

  private static final Logger log = LoggerFactory.getLogger(AuthService.class);

  private static final String DUMMY_PASSWORD = "dummy-password-used-only-for-timing";

  private final SysUserMapper users;
  private final PasswordEncoder encoder;
  private final JwtService jwt;
  private final RefreshTokenStore refreshTokens;
  private final LoginAttemptLimiter limiter;

  /** 账号不存在时拿它做一次真实的 BCrypt 比较，抹平响应时间，防止通过快慢区分账号是否存在。 */
  private final String dummyHash;

  public AuthService(
      SysUserMapper users,
      PasswordEncoder encoder,
      JwtService jwt,
      RefreshTokenStore refreshTokens,
      LoginAttemptLimiter limiter) {
    this.users = users;
    this.encoder = encoder;
    this.jwt = jwt;
    this.refreshTokens = refreshTokens;
    this.limiter = limiter;
    this.dummyHash = encoder.encode(DUMMY_PASSWORD);
  }

  public TokenResponse login(String username, String password) {
    // 先计数、后验证：并发的请求在这里就被挡住，不会都去做 60 多毫秒的 BCrypt（ADR 0016 I2）
    if (!limiter.tryAttempt(username)) {
      // 锁定期间不检查密码：继续检查，攻击者仍然可以无限次地试
      throw new BusinessException(
          ErrorCode.TOO_MANY_REQUESTS,
          "登录失败次数过多，请 " + limiter.lockDuration().toMinutes() + " 分钟后再试");
    }
    // 含 NUL 的用户名不可能存在，数据库也查不了它（22021 会变成 500）：当作账号不存在，仍然计数、仍然比对一次
    SysUser user = TextChecks.hasIllegalChars(username) ? null : users.findByUsername(username);
    if (!authenticates(user, password)) {
      limiter.recordFailure(username);
      // 账号不存在、密码错误、账号被禁用：同一个错误，不暴露账号状态
      throw new BusinessException(ErrorCode.BAD_CREDENTIALS);
    }
    limiter.reset(username);
    users.touchLastLogin(user.getId());
    log.info("用户登录成功 userId={}", user.getId());
    return issue(user.getId());
  }

  public TokenResponse refresh(String refreshToken) {
    long userId =
        refreshTokens
            .consume(refreshToken)
            .orElseThrow(
                () -> new BusinessException(ErrorCode.UNAUTHORIZED, "refresh token 无效或已过期"));
    SysUser user = users.selectById(userId);
    if (user == null || !Boolean.TRUE.equals(user.getEnabled())) {
      refreshTokens.revokeAll(userId);
      throw new BusinessException(ErrorCode.UNAUTHORIZED, "refresh token 无效或已过期");
    }
    return issue(userId);
  }

  /** 重复登出、不属于自己的或无效的 token 都当作成功，调用方不需要区分。 */
  public void logout(long userId, String refreshToken) {
    refreshTokens.revoke(refreshToken, userId);
  }

  private boolean authenticates(SysUser user, String password) {
    if (user == null || PasswordPolicy.exceedsBcryptLimit(password)) {
      // 超过 72 字节：BCrypt 只比较前 72 字节，"A"×72 加任意后缀都会匹配，所以不交给它
      encoder.matches(DUMMY_PASSWORD, dummyHash);
      return false;
    }
    boolean matches = encoder.matches(password, user.getPasswordHash());
    return matches && Boolean.TRUE.equals(user.getEnabled());
  }

  private TokenResponse issue(long userId) {
    JwtService.AccessToken access = jwt.issueAccessToken(userId);
    return new TokenResponse(
        access.value(), refreshTokens.issue(userId), access.expiresInSeconds());
  }
}
