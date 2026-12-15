package com.implmind.server.common.db;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * V2 在一个全新的、空的 PostgreSQL 上执行（不经过 Spring，也没有口令同步）：角色创建时是 NOLOGIN 且没有口令；
 * 同一个集群里的第二个库再执行也成功（角色已存在，只重新授权）。
 */
class AiRoleMigrationTest {

  private static PostgreSQLContainer postgres;

  @BeforeAll
  static void start() throws Exception {
    postgres =
        new PostgreSQLContainer(
            DockerImageName.parse("pgvector/pgvector:0.8.7-pg18")
                .asCompatibleSubstituteFor("postgres"));
    postgres.start();
    migrate(postgres.getDatabaseName());
  }

  @AfterAll
  static void stop() {
    postgres.stop();
  }

  private static String url(String database) {
    return "jdbc:postgresql://"
        + postgres.getHost()
        + ":"
        + postgres.getMappedPort(5432)
        + "/"
        + database;
  }

  private static Connection owner(String database) throws SQLException {
    return DriverManager.getConnection(
        url(database), postgres.getUsername(), postgres.getPassword());
  }

  private static void migrate(String database) {
    Flyway.configure()
        .dataSource(url(database), postgres.getUsername(), postgres.getPassword())
        .locations("classpath:db/migration")
        .load()
        .migrate();
  }

  private static boolean has(String database, String sql) throws SQLException {
    try (Connection conn = owner(database);
        ResultSet rs = conn.createStatement().executeQuery(sql)) {
      rs.next();
      return rs.getBoolean(1);
    }
  }

  @Test
  void theRoleIsCreatedWithoutLoginAndWithoutAPassword() throws Exception {
    try (Connection conn = owner(postgres.getDatabaseName());
        ResultSet rs =
            conn.createStatement()
                .executeQuery(
                    "SELECT r.rolcanlogin, a.rolpassword FROM pg_roles r "
                        + "JOIN pg_authid a ON a.oid = r.oid WHERE r.rolname = 'implmind_ai'")) {
      assertThat(rs.next()).isTrue();
      assertThat(rs.getBoolean("rolcanlogin")).isFalse();
      assertThat(rs.getString("rolpassword")).isNull();
    }
  }

  @Test
  void nobodyCanLogInAsTheRoleBeforeAPasswordIsSynced() {
    for (String attempt : new String[] {"", "guess", "implmind_ai", "test"}) {
      assertThatThrownBy(() ->
              DriverManager.getConnection(url(postgres.getDatabaseName()), "implmind_ai", attempt)
                  .close())
          .isInstanceOf(SQLException.class);
    }
  }

  @Test
  void theSecondDatabaseInTheSameClusterGetsTheSameGrantsEvenThoughTheRoleAlreadyExists()
      throws Exception {
    try (Connection conn = owner(postgres.getDatabaseName());
        Statement statement = conn.createStatement()) {
      statement.execute("CREATE DATABASE second");
    }

    migrate("second");

    for (String database : new String[] {postgres.getDatabaseName(), "second"}) {
      assertThat(has(database, "SELECT has_table_privilege('implmind_ai', 'chunk', 'INSERT')"))
          .as(database + ": chunk INSERT")
          .isTrue();
      assertThat(has(database, "SELECT has_table_privilege('implmind_ai', 'chunk', 'UPDATE')"))
          .as(database + ": chunk UPDATE")
          .isFalse();
      assertThat(
              has(
                  database,
                  "SELECT has_column_privilege('implmind_ai', 'document', 'status', 'UPDATE')"))
          .isTrue();
      assertThat(
              has(
                  database,
                  "SELECT has_column_privilege('implmind_ai', 'document', 'file_hash', 'UPDATE')"))
          .isFalse();
      assertThat(
              has(
                  database,
                  "SELECT has_column_privilege('implmind_ai', 'ingest_task', 'published_at', 'UPDATE')"))
          .isFalse();
      assertThat(has(database, "SELECT has_table_privilege('implmind_ai', 'sys_user', 'SELECT')"))
          .as(database + ": sys_user SELECT")
          .isFalse();
    }
  }

  @Test
  void theRoleKeepsAccessToTheSchemaEvenWhenPublicAccessWasRevokedAsHardening() throws Exception {
    String v2 =
        Files.readString(
            Path.of("src/main/resources/db/migration/V2__ai_role.sql"), StandardCharsets.UTF_8);
    String database = postgres.getDatabaseName();
    try (Connection conn = owner(database);
        Statement statement = conn.createStatement()) {
      // 常见的加固：不让所有人使用 public 模式。角色必须靠 V2 里显式的 USAGE 授权保住访问
      statement.execute("REVOKE USAGE ON SCHEMA public FROM PUBLIC");
      try {
        statement.execute(v2);
        assertThat(has(database, "SELECT has_schema_privilege('implmind_ai', 'public', 'USAGE')"))
            .isTrue();
      } finally {
        statement.execute("GRANT USAGE ON SCHEMA public TO PUBLIC");
      }
    }
  }

  @Test
  void aRolePrecreatedWithWidePrivilegesIsBroughtBackToTheMinimumButKeepsItsLogin()
      throws Exception {
    // 运维预先把角色建成了宽权限的（ADR 0016 S7）：V2 只会授权，不会收回
    String v3 =
        Files.readString(
            Path.of("src/main/resources/db/migration/V3__ai_role_attributes.sql"),
            StandardCharsets.UTF_8);
    String database = postgres.getDatabaseName();
    try (Connection conn = owner(database);
        Statement statement = conn.createStatement()) {
      try {
        statement.execute(
            "ALTER ROLE implmind_ai SUPERUSER CREATEDB CREATEROLE REPLICATION BYPASSRLS INHERIT"
                + " LOGIN PASSWORD 'whatever-the-operator-set'");
        assertThat(has(database, "SELECT rolsuper FROM pg_roles WHERE rolname = 'implmind_ai'"))
            .as("前提：角色确实是超级用户")
            .isTrue();

        statement.execute(v3);

        try (ResultSet rs =
            statement.executeQuery(
                "SELECT rolsuper, rolcreatedb, rolcreaterole, rolreplication, rolbypassrls,"
                    + " rolinherit, rolcanlogin FROM pg_roles WHERE rolname = 'implmind_ai'")) {
          assertThat(rs.next()).isTrue();
          assertThat(rs.getBoolean("rolsuper")).isFalse();
          assertThat(rs.getBoolean("rolcreatedb")).isFalse();
          assertThat(rs.getBoolean("rolcreaterole")).isFalse();
          assertThat(rs.getBoolean("rolreplication")).isFalse();
          assertThat(rs.getBoolean("rolbypassrls")).isFalse();
          assertThat(rs.getBoolean("rolinherit")).isFalse();
          // 登录和口令不归这个脚本管
          assertThat(rs.getBoolean("rolcanlogin")).isTrue();
        }
        // 口令也没被动过：仍然能用原来的口令登录
        DriverManager.getConnection(url(database), "implmind_ai", "whatever-the-operator-set")
            .close();
      } finally {
        // 恢复成测试的初始状态，别影响别的用例
        statement.execute("ALTER ROLE implmind_ai NOLOGIN PASSWORD NULL");
      }
    }
  }

  @Test
  void flywayAppliesVersionThreeAfterVersionTwo() throws Exception {
    try (Connection conn = owner(postgres.getDatabaseName());
        ResultSet rs =
            conn.createStatement()
                .executeQuery(
                    "SELECT string_agg(version, ',' ORDER BY installed_rank) FROM"
                        + " flyway_schema_history WHERE success")) {
      rs.next();
      assertThat(rs.getString(1)).isEqualTo("1,2,3");
    }
  }

  @Test
  void theScriptCanBeRunAgainOnTheSameDatabaseWithoutError() throws Exception {
    // Python 的测试夹具和开发工具都是把迁移脚本原样执行，不经过 Flyway 的版本表
    String v2 =
        Files.readString(
            Path.of("src/main/resources/db/migration/V2__ai_role.sql"), StandardCharsets.UTF_8);

    try (Connection conn = owner(postgres.getDatabaseName())) {
      conn.createStatement().execute(v2);
      conn.createStatement().execute(v2);
    }

    assertThat(
            has(
                postgres.getDatabaseName(),
                "SELECT has_table_privilege('implmind_ai', 'chunk', 'DELETE')"))
        .isTrue();
  }
}
