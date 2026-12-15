package com.implmind.server.common.db;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 每次启动都把环境变量里的口令同步给 Python 的数据库角色，并允许它登录（docs/adr/0014）。
 *
 * <p>角色由 Flyway 的 V2 创建，创建时是 NOLOGIN 且没有口令。改口令只需要改环境变量并重启 Java。
 *
 * <p>{@code ALTER ROLE} 不能带参数，所以口令通过 {@code set_config} 的绑定参数传进事务，再由 {@code format('%L')} 在服务器端做
 * SQL 转义后拼进语句：口令里有引号也不会破坏语句；发给服务器的语句文本里不含口令，开启 {@code log_statement = ddl} 也不会把它记进日志。
 */
@Component
public class AiRoleInitializer implements ApplicationRunner {

  private static final Logger log = LoggerFactory.getLogger(AiRoleInitializer.class);

  private final JdbcTemplate jdbc;
  private final TransactionTemplate tx;
  private final AiRoleProperties props;

  public AiRoleInitializer(
      JdbcTemplate jdbc, PlatformTransactionManager txManager, AiRoleProperties props) {
    this.jdbc = jdbc;
    this.tx = new TransactionTemplate(txManager);
    this.props = props;
  }

  @Override
  public void run(ApplicationArguments args) {
    sync();
  }

  /** 同步口令。可以重复执行；测试里用它轮换口令。 */
  public void sync() {
    tx.executeWithoutResult(status -> {
      // 第三个参数 true：只在当前事务内有效，提交后这个设置就消失了
      jdbc.queryForObject(
          "SELECT set_config('implmind.ai_role_password', ?, true)",
          String.class,
          props.password());
      // 动态语句一旦报错，PostgreSQL 会在 CONTEXT 里原样打印整条语句（口令就在里面，Java 的异常和
      // 数据库日志都会带上）。所以捕获后只用 SQLSTATE 重新抛出，不带语句文本（ADR 0016 I1）
      jdbc.execute(
          "DO $$ BEGIN EXECUTE format('ALTER ROLE "
              + AiRoleProperties.ROLE
              + " LOGIN PASSWORD %L', current_setting('implmind.ai_role_password'));"
              + " EXCEPTION WHEN OTHERS THEN"
              + " RAISE EXCEPTION '同步角色 "
              + AiRoleProperties.ROLE
              + " 的口令失败（SQLSTATE %）', SQLSTATE USING ERRCODE = SQLSTATE;"
              + " END $$");
    });
    log.info("已同步 Python 数据库角色 {} 的口令", AiRoleProperties.ROLE);
  }
}
