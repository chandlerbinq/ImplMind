package com.implmind.server.common.db;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

import com.implmind.server.ApiTestSupport;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.transaction.PlatformTransactionManager;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Python 专用数据库角色的权限矩阵（docs/adr/0014）：用真实的 PostgreSQL，以 {@code implmind_ai} 登录，逐项验证 "Python
 * 要做的都能做，其余的一律被拒绝"。
 */
class AiDatabaseRoleTest extends ApiTestSupport {

  private static final String ROLE = "implmind_ai";

  /** PostgreSQL 的 insufficient_privilege。 */
  private static final String PERMISSION_DENIED = "42501";

  @Value("${implmind.ai-role.password}")
  String password;

  @Autowired AiRoleInitializer initializer;
  @Autowired DataSource dataSource;
  @Autowired PlatformTransactionManager txManager;
  @Autowired PostgreSQLContainer postgres;

  private long kb;
  private long document;
  private long task;

  @BeforeEach
  void seed() {
    long user = createUser("root", PASSWORD, "ADMIN", true);
    kb =
        jdbc.queryForObject(
            "INSERT INTO knowledge_base (name, created_by) VALUES ('A', ?) RETURNING id",
            Long.class,
            user);
    document =
        jdbc.queryForObject(
            "INSERT INTO document (kb_id, file_name, file_type, file_size, file_hash, storage_path,"
                + " status, uploaded_by) VALUES (?, 'a.pdf', 'pdf', 10, 'hash', '1/a.pdf',"
                + " 'PROCESSING', ?) RETURNING id",
            Long.class,
            kb,
            user);
    task =
        jdbc.queryForObject(
            "INSERT INTO ingest_task (doc_id, kb_id, action, status, attempts) "
                + "VALUES (?, ?, 'index', 'PROCESSING', 1) RETURNING id",
            Long.class,
            document,
            kb);
    jdbc.update(
        "INSERT INTO chunk (doc_id, kb_id, chunk_index, content, char_count, embedding) "
            + "VALUES (?, ?, 0, '旧内容', 3, array_fill(0.1::real, ARRAY[1024])::vector)",
        document,
        kb);
  }

  /** 无论测试里改过口令没有，都恢复成配置里的那个，别影响后面的测试。 */
  @AfterEach
  void restorePassword() {
    initializer.sync();
  }

  // ------------------------------------------------------------------ 辅助

  private String url() throws SQLException {
    try (Connection owner = dataSource.getConnection()) {
      return owner.getMetaData().getURL();
    }
  }

  private Connection connectAsRole(String rolePassword) throws SQLException {
    return DriverManager.getConnection(url(), ROLE, rolePassword);
  }

  /** 以 implmind_ai 执行一条语句，返回受影响的行数。 */
  private int run(String sql) throws SQLException {
    try (Connection conn = connectAsRole(password);
        Statement statement = conn.createStatement()) {
      return statement.executeUpdate(sql);
    }
  }

  private void assertDenied(String sql) {
    assertThatThrownBy(() -> run(sql))
        .as(sql)
        .isInstanceOfSatisfying(
            SQLException.class,
            e ->
                assertThat(e.getSQLState()).as("SQLSTATE of: " + sql).isEqualTo(PERMISSION_DENIED));
  }

  private String ownerString(String sql) {
    return jdbc.queryForObject(sql, String.class);
  }

  // ------------------------------------------------------------------ 角色本身

  @Test
  void theRoleCanLogInButHasNoSpecialAttributes() {
    var row =
        jdbc.queryForMap(
            "SELECT rolcanlogin, rolsuper, rolcreatedb, rolcreaterole, rolreplication, "
                + "rolbypassrls, rolinherit FROM pg_roles WHERE rolname = ?",
            ROLE);

    assertThat(row.get("rolcanlogin")).isEqualTo(true);
    assertThat(row.get("rolsuper")).isEqualTo(false);
    assertThat(row.get("rolcreatedb")).isEqualTo(false);
    assertThat(row.get("rolcreaterole")).isEqualTo(false);
    assertThat(row.get("rolreplication")).isEqualTo(false);
    assertThat(row.get("rolbypassrls")).isEqualTo(false);
    assertThat(row.get("rolinherit")).isEqualTo(false);
    // 不是任何角色的成员：没有从别的角色继承来的权限
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM pg_auth_members WHERE member = "
                    + "(SELECT oid FROM pg_roles WHERE rolname = ?)",
                Integer.class,
                ROLE))
        .isZero();
  }

  @Test
  void theConfiguredPasswordWorksAndAWrongOneDoesNot() throws Exception {
    try (Connection conn = connectAsRole(password);
        ResultSet rs = conn.createStatement().executeQuery("SELECT current_user")) {
      rs.next();
      assertThat(rs.getString(1)).isEqualTo(ROLE);
    }

    assertThatThrownBy(() -> connectAsRole(password + "x").close())
        .isInstanceOfSatisfying(
            SQLException.class, e -> assertThat(e.getSQLState()).isEqualTo("28P01"));
  }

  @Test
  void changingThePasswordInTheEnvironmentAndRestartingRotatesIt() throws Exception {
    String rotated = "rotated-password-0123456789";

    new AiRoleInitializer(jdbc, txManager, new AiRoleProperties(rotated)).sync();

    assertThatThrownBy(() -> connectAsRole(password).close())
        .isInstanceOfSatisfying(
            SQLException.class, e -> assertThat(e.getSQLState()).isEqualTo("28P01"));
    connectAsRole(rotated).close();
  }

  @Test
  void syncingTwiceIsHarmless() throws Exception {
    initializer.sync();
    initializer.sync();

    connectAsRole(password).close();
  }

  @Test
  void aPasswordWithQuotesAndOtherSqlCharactersIsStoredExactly() throws Exception {
    String awkward = "p'a\"s$s\\w{}%L;--ok?\n!";

    new AiRoleInitializer(jdbc, txManager, new AiRoleProperties(awkward)).sync();

    connectAsRole(awkward).close();
  }

  @Test
  void thePasswordIsNotLeftBehindInASessionSetting() {
    initializer.sync();

    String leftover =
        ownerString("SELECT coalesce(current_setting('implmind.ai_role_password', true), '')");

    assertThat(leftover).isEmpty();
  }

  // ------------------------------------------------------------------ 失败时不泄露口令（ADR 0016 I1）

  private static String allMessages(Throwable thrown) {
    StringBuilder all = new StringBuilder();
    for (Throwable t = thrown; t != null; t = t.getCause()) {
      all.append(t.getMessage()).append('\n');
    }
    return all.toString();
  }

  /** 让"同步口令"必然失败：把角色改名，使 ALTER ROLE implmind_ai 找不到它。用完恢复。 */
  private void withTheRoleMissing(Runnable body) {
    jdbc.execute("ALTER ROLE implmind_ai RENAME TO implmind_ai_renamed");
    try {
      body.run();
    } finally {
      jdbc.execute("ALTER ROLE implmind_ai_renamed RENAME TO implmind_ai");
    }
  }

  @Test
  void aFailedPasswordSyncRevealsThePasswordNeitherInTheExceptionNorInTheDatabaseLog() {
    String secret = "must-never-be-logged-" + System.nanoTime();
    AiRoleInitializer failing =
        new AiRoleInitializer(jdbc, txManager, new AiRoleProperties(secret));

    withTheRoleMissing(() -> {
      Throwable thrown = catchThrowable(failing::sync);

      assertThat(thrown).as("同步应当失败").isNotNull();
      assertThat(allMessages(thrown)).doesNotContain(secret).contains("SQLSTATE");
      assertThat(postgres.getLogs()).as("数据库服务端的日志").doesNotContain(secret);
    });
  }

  private static String sqlStateOf(Throwable thrown) {
    for (Throwable t = thrown; t != null; t = t.getCause()) {
      if (t instanceof SQLException e) {
        return e.getSQLState();
      }
    }
    return null;
  }

  @Test
  void aFailedPasswordSyncKeepsTheOriginalSqlState() {
    AiRoleInitializer failing =
        new AiRoleInitializer(
            jdbc, txManager, new AiRoleProperties("any-password-" + System.nanoTime()));

    withTheRoleMissing(() -> {
      Throwable thrown = catchThrowable(failing::sync);

      // ALTER ROLE 找不到角色是 42704（undefined_object）。重新抛出时必须保留这个码：
      // 它是现在唯一的诊断信息，Spring 也靠它把异常翻译成具体类型
      assertThat(sqlStateOf(thrown)).isEqualTo("42704");
      assertThat(allMessages(thrown)).contains("SQLSTATE 42704");
    });
  }

  @Test
  void controlTheUnguardedFormWouldHaveLeakedIntoTheDatabaseLog() {
    // 对照：没有异常块的写法确实会把口令带进数据库日志。证明上面那个测试读得到日志，不是空转
    String secret = "would-have-leaked-" + System.nanoTime();

    withTheRoleMissing(() -> {
      Throwable thrown =
          catchThrowable(() ->
              jdbc.queryForObject(
                  "SELECT set_config('implmind.ai_role_password', ?, false)",
                  String.class,
                  secret));
      assertThat(thrown).isNull();
      Throwable failed =
          catchThrowable(() ->
              jdbc.execute(
                  "DO $$ BEGIN EXECUTE format('ALTER ROLE implmind_ai LOGIN PASSWORD %L',"
                      + " current_setting('implmind.ai_role_password')); END $$"));
      assertThat(failed).isNotNull();
    });

    assertThat(postgres.getLogs()).contains("would-have-leaked-");
    jdbc.queryForObject("SELECT set_config('implmind.ai_role_password', '', false)", String.class);
  }

  // ------------------------------------------------------------------ 允许的操作：Python 实际执行的 SQL

  @Test
  void theRoleCanReadTheTablesItNeeds() throws Exception {
    for (String table : new String[] {"chunk", "document", "ingest_task", "knowledge_base"}) {
      try (Connection conn = connectAsRole(password);
          ResultSet rs = conn.createStatement().executeQuery("SELECT count(*) FROM " + table)) {
        rs.next();
        assertThat(rs.getInt(1)).as(table).isEqualTo(1);
      }
    }
  }

  @Test
  void theRoleCanClaimATaskAndRecordItsResult() throws Exception {
    assertThat(
            run(
                "UPDATE ingest_task SET status = 'PROCESSING', attempts = attempts + 1, "
                    + "started_at = COALESCE(started_at, now()) WHERE id = "
                    + task
                    + " AND status IN ('PENDING', 'PROCESSING') AND attempts < 3"))
        .isEqualTo(1);
    assertThat(
            run(
                "UPDATE ingest_task SET status = 'FAILED', finished_at = now(), error_msg = 'x' "
                    + "WHERE id = "
                    + task
                    + " AND status = 'PROCESSING' AND updated_at < now() + interval '1 hour'"))
        .isEqualTo(1);

    var row =
        jdbc.queryForMap("SELECT status, attempts, error_msg FROM ingest_task WHERE id = ?", task);
    assertThat(row.get("status")).isEqualTo("FAILED");
    assertThat(row.get("attempts")).isEqualTo(2);
    assertThat(row.get("error_msg")).isEqualTo("x");
  }

  @Test
  void theRoleCanMoveADocumentThroughItsStates() throws Exception {
    assertThat(
            run(
                "UPDATE document SET status = 'READY', chunk_count = 3, error_msg = NULL WHERE id = "
                    + document))
        .isEqualTo(1);
    assertThat(
            run("UPDATE document SET status = 'FAILED', error_msg = 'boom' WHERE id = " + document))
        .isEqualTo(1);

    var row =
        jdbc.queryForMap(
            "SELECT status, chunk_count, error_msg FROM document WHERE id = ?", document);
    assertThat(row.get("status")).isEqualTo("FAILED");
    assertThat(row.get("chunk_count")).isEqualTo(3);
    assertThat(row.get("error_msg")).isEqualTo("boom");
  }

  @Test
  void theUpdatedAtTriggerStillWorksEvenThoughTheRoleCannotSetThatColumn() throws Exception {
    assertThat(ownerString("SELECT updated_at::text FROM document WHERE id = " + document))
        .isNull();

    run("UPDATE document SET status = 'READY' WHERE id = " + document);

    assertThat(ownerString("SELECT updated_at::text FROM document WHERE id = " + document))
        .isNotNull();
  }

  @Test
  void theRoleCanReplaceChunksTheWayReindexingDoes() throws Exception {
    assertThat(run("DELETE FROM chunk WHERE doc_id = " + document)).isEqualTo(1);
    // chunk.id 是 identity 列：插入不需要序列的权限
    try (Connection conn = connectAsRole(password);
        PreparedStatement insert =
            conn.prepareStatement(
                "INSERT INTO chunk (doc_id, kb_id, chunk_index, content, heading_path, page_no, "
                    + "char_count, embedding, tsv) VALUES (?, ?, 0, '新内容', '手册 > 安装', 3, 3, "
                    + "array_fill(0.2::real, ARRAY[1024])::vector, to_tsvector('simple', '新 内容'))")) {
      insert.setLong(1, document);
      insert.setLong(2, kb);
      assertThat(insert.executeUpdate()).isEqualTo(1);
    }

    assertThat(ownerString("SELECT content FROM chunk WHERE doc_id = " + document))
        .isEqualTo("新内容");
  }

  @Test
  void theRoleCanDeleteAWholeKnowledgeBasesChunks() throws Exception {
    assertThat(run("DELETE FROM chunk WHERE kb_id = " + kb)).isEqualTo(1);
  }

  @Test
  void theRoleCanRunTheRetrievalQuery() throws Exception {
    try (Connection conn = connectAsRole(password)) {
      conn.setAutoCommit(false);
      conn.createStatement()
          .execute(
              "SELECT set_config('hnsw.iterative_scan', 'relaxed_order', true), "
                  + "set_config('hnsw.ef_search', '100', true)");
      try (PreparedStatement query =
          conn.prepareStatement(
              "SELECT c.id, c.content, 1 - (c.embedding <=> array_fill(0.1::real, ARRAY[1024])::vector) "
                  + "AS score FROM chunk c "
                  + "JOIN document d ON d.id = c.doc_id AND d.kb_id = c.kb_id AND d.deleted = false "
                  + "JOIN knowledge_base k ON k.id = c.kb_id AND k.deleted = false "
                  + "WHERE c.kb_id = ANY(?) ORDER BY c.embedding <=> "
                  + "array_fill(0.1::real, ARRAY[1024])::vector LIMIT 5")) {
        query.setArray(1, conn.createArrayOf("bigint", new Long[] {kb}));
        try (ResultSet rs = query.executeQuery()) {
          assertThat(rs.next()).isTrue();
          assertThat(rs.getString("content")).isEqualTo("旧内容");
        }
      }
      conn.commit();
    }
  }

  // ------------------------------------------------------------------ 拒绝的操作

  @ParameterizedTest
  @ValueSource(
      strings = {
        "sys_user",
        "kb_member",
        "conversation",
        "message",
        "feedback",
        "eval_case",
        "eval_run",
        "flyway_schema_history"
      })
  void theRoleCannotEvenReadTheTablesItDoesNotNeed(String table) {
    assertDenied("SELECT * FROM " + table + " LIMIT 1");
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        // 知识库只读
        "UPDATE knowledge_base SET deleted = true",
        "UPDATE knowledge_base SET name = 'x'",
        "DELETE FROM knowledge_base",
        "INSERT INTO knowledge_base (name, created_by) VALUES ('x', 1)",
        // 文档：只能改三个状态列
        "UPDATE document SET file_hash = 'x'",
        "UPDATE document SET deleted = true",
        "UPDATE document SET kb_id = 1",
        "UPDATE document SET storage_path = '../etc/passwd'",
        "UPDATE document SET file_name = 'x'",
        "UPDATE document SET file_type = 'md'",
        "UPDATE document SET file_size = 1",
        "UPDATE document SET uploaded_by = 1",
        "UPDATE document SET status = 'READY', deleted = true",
        "DELETE FROM document",
        "INSERT INTO document (kb_id, file_name, file_type, file_size, file_hash, storage_path,"
            + " uploaded_by) VALUES (1, 'a', 'pdf', 1, 'h', 'p', 1)",
        // 入库任务：不能改 published_at，也不能改任务本身是什么
        "UPDATE ingest_task SET published_at = now()",
        "UPDATE ingest_task SET doc_id = 1",
        "UPDATE ingest_task SET kb_id = 1",
        "UPDATE ingest_task SET action = 'delete_kb'",
        "DELETE FROM ingest_task",
        "INSERT INTO ingest_task (kb_id, action) VALUES (1, 'index')",
        // 切片：只增删，不改
        "UPDATE chunk SET content = 'x'",
        "UPDATE chunk SET kb_id = 1",
        "TRUNCATE chunk",
        // 结构
        "DROP TABLE chunk",
        "ALTER TABLE chunk ADD COLUMN evil int",
        "CREATE TABLE evil (id int)",
        "CREATE INDEX evil_idx ON chunk (doc_id)",
        "CREATE TRIGGER evil BEFORE INSERT ON chunk FOR EACH ROW EXECUTE FUNCTION set_updated_at()",
        // 角色与服务器
        "CREATE ROLE evil",
        "CREATE DATABASE evil",
        "ALTER ROLE implmind_ai SUPERUSER",
        "SET ROLE test",
        "SELECT pg_read_file('/etc/passwd')",
        "COPY chunk TO PROGRAM 'id'"
      })
  void everythingElseIsRefusedWithPermissionDenied(String sql) {
    assertDenied(sql);
  }

  @Test
  void nothingWasChangedByTheRefusedStatements() {
    // 上面的语句都被拒绝；再确认数据原封不动
    assertThat(jdbc.queryForObject("SELECT count(*) FROM chunk", Integer.class)).isEqualTo(1);
    assertThat(ownerString("SELECT file_hash FROM document WHERE id = " + document))
        .isEqualTo("hash");
  }

  @Test
  void aTableAddedByALaterMigrationIsInvisibleToTheRoleUntilItIsGrantedExplicitly()
      throws Exception {
    jdbc.execute("CREATE TABLE later_migration_table (id int)");
    try {
      assertDenied("SELECT * FROM later_migration_table");
      assertDenied("INSERT INTO later_migration_table VALUES (1)");
    } finally {
      jdbc.execute("DROP TABLE later_migration_table");
    }
  }

  @Test
  void theRoleHasNoRightToCreateObjectsInThePublicSchema() throws Exception {
    try (Connection conn = connectAsRole(password);
        ResultSet rs =
            conn.createStatement()
                .executeQuery("SELECT has_schema_privilege('public', 'CREATE')")) {
      rs.next();
      assertThat(rs.getBoolean(1)).isFalse();
    }
  }
}
