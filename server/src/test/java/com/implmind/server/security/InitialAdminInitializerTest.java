package com.implmind.server.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.implmind.server.TestcontainersConfiguration;
import com.implmind.server.security.service.InitialAdminInitializer;
import com.implmind.server.user.mapper.SysUserMapper;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;

/** 初始管理员（ADR 0009）：只在用户表为空时创建；变量不合规就拒绝启动。 */
@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class InitialAdminInitializerTest {

  private static final String SECRET = "x".repeat(32);

  @Autowired SysUserMapper users;
  @Autowired PasswordEncoder encoder;
  @Autowired JdbcTemplate jdbc;

  @BeforeEach
  void emptyTable() {
    jdbc.execute("TRUNCATE sys_user CASCADE");
  }

  private InitialAdminInitializer initializer(String username, String password) {
    return new InitialAdminInitializer(
        users, encoder, new SecurityProperties(SECRET, 30, 7, username, password, 5, 15));
  }

  private void run(String username, String password) {
    initializer(username, password).run(null);
  }

  @Test
  void anEmptyTableGetsAnEnabledAdminWithAHashedPassword() {
    run("root", "a-good-password");

    Map<String, Object> row = jdbc.queryForMap("SELECT * FROM sys_user");
    assertThat(row.get("username")).isEqualTo("root");
    assertThat(row.get("system_role")).isEqualTo("ADMIN");
    assertThat(row.get("enabled")).isEqualTo(true);
    assertThat(row.get("display_name")).isEqualTo("root");
    String hash = (String) row.get("password_hash");
    assertThat(hash).doesNotContain("a-good-password");
    assertThat(encoder.matches("a-good-password", hash)).isTrue();
  }

  @Test
  void aNonEmptyTableIsLeftAlone() {
    jdbc.update(
        "INSERT INTO sys_user (username, password_hash, display_name) VALUES ('alice', 'hash', 'A')");

    run("root", "a-good-password");

    assertThat(jdbc.queryForObject("SELECT count(*) FROM sys_user", Integer.class)).isEqualTo(1);
    assertThat(jdbc.queryForObject("SELECT username FROM sys_user", String.class))
        .isEqualTo("alice");
  }

  @Test
  void runningTwiceNeitherDuplicatesNorChangesThePassword() {
    run("root", "a-good-password");
    String firstHash = jdbc.queryForObject("SELECT password_hash FROM sys_user", String.class);

    run("root", "a-different-password"); // 表已不为空：整个跳过

    assertThat(jdbc.queryForObject("SELECT count(*) FROM sys_user", Integer.class)).isEqualTo(1);
    assertThat(jdbc.queryForObject("SELECT password_hash FROM sys_user", String.class))
        .isEqualTo(firstHash);
  }

  @Test
  void aRaceWithAnotherInstanceThatCreatedTheSameUsernameDoesNothing() {
    // 两个实例同时看到空表：后到的插入遇到冲突，不报错也不覆盖
    assertThat(users.insertAdminIfAbsent("root", "first-hash", "root")).isEqualTo(1);
    assertThat(users.insertAdminIfAbsent("root", "second-hash", "root")).isZero();
    assertThat(jdbc.queryForObject("SELECT password_hash FROM sys_user", String.class))
        .isEqualTo("first-hash");
  }

  @Test
  void aMissingOrNonCompliantPasswordRefusesToStartWithoutEchoingIt() {
    for (String bad : new String[] {"", "   ", null, "Zq9#kLm", "a".repeat(73)}) {
      assertThatThrownBy(() -> run("root", bad))
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("ADMIN_PASSWORD")
          .hasMessageContaining("8 到 72");
    }
    assertThatThrownBy(() -> run("root", "Zq9#kLm")).hasMessageNotContaining("Zq9#kLm");
    assertThat(jdbc.queryForObject("SELECT count(*) FROM sys_user", Integer.class)).isZero();
  }

  @Test
  void aBadUsernameRefusesToStart() {
    // 与创建用户的接口同一条规则：含空格、中文、斜杠、NUL 的用户名也不行
    for (String bad :
        new String[] {
          "", "  ", null, "n".repeat(65), "a b", "管理员", "a/b", "a\u0000b", "a;b", "名字"
        }) {
      assertThatThrownBy(() -> run(bad, "a-good-password"))
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("ADMIN_USERNAME");
    }
  }

  @Test
  void theUsernameCharactersThatTheUserApiAllowsAreAllAccepted() {
    run("A_b.c@d-9", "a-good-password");
    assertThat(jdbc.queryForObject("SELECT count(*) FROM sys_user", Integer.class)).isEqualTo(1);
    emptyTable();
    run("n".repeat(64), "a-good-password");
    assertThat(jdbc.queryForObject("SELECT count(*) FROM sys_user", Integer.class)).isEqualTo(1);
  }

  @Test
  void aNonCompliantPasswordIsIgnoredWhenTheTableAlreadyHasUsers() {
    jdbc.update(
        "INSERT INTO sys_user (username, password_hash, display_name) VALUES ('alice', 'hash', 'A')");
    run("root", ""); // 不需要创建管理员，所以变量是否合规无关紧要
  }
}
