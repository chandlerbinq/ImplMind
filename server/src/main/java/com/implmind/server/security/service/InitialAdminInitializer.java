package com.implmind.server.security.service;

import com.implmind.server.security.PasswordPolicy;
import com.implmind.server.security.SecurityProperties;
import com.implmind.server.user.UserRules;
import com.implmind.server.user.mapper.SysUserMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;

/**
 * 启动时用户表为空，才用环境变量创建初始管理员（ARCHITECTURE.md 第 8 节，ADR 0009）。
 *
 * <p>表为空而变量缺失或不合规：启动失败并说明原因，不使用任何默认密码。表不为空：整个跳过，不改已有账号。
 */
@Component
public class InitialAdminInitializer implements ApplicationRunner {

  private static final Logger log = LoggerFactory.getLogger(InitialAdminInitializer.class);

  private final SysUserMapper users;
  private final PasswordEncoder encoder;
  private final SecurityProperties props;

  public InitialAdminInitializer(
      SysUserMapper users, PasswordEncoder encoder, SecurityProperties props) {
    this.users = users;
    this.encoder = encoder;
    this.props = props;
  }

  @Override
  public void run(ApplicationArguments args) {
    if (users.selectCount(null) > 0) {
      log.info("用户表不为空，跳过初始管理员");
      return;
    }
    String username = props.adminUsername();
    if (!UserRules.isValidUsername(username)) {
      // 与创建用户的接口同一条规则（ADR 0016 S11）：否则用这个账号登录后，别的地方对它的处理会不一致
      throw new IllegalStateException(
          "用户表为空，需要创建初始管理员：ADMIN_USERNAME " + UserRules.USERNAME_MESSAGE);
    }
    if (!PasswordPolicy.isValid(props.adminPassword())) {
      // 只说明规则，不回显口令
      throw new IllegalStateException(
          "用户表为空，需要创建初始管理员：ADMIN_PASSWORD 未设置或不合规。" + PasswordPolicy.DESCRIPTION);
    }
    int inserted =
        users.insertAdminIfAbsent(username, encoder.encode(props.adminPassword()), username);
    log.info("初始管理员 {}：{}", username, inserted == 1 ? "已创建" : "已存在，未改动");
  }
}
