package com.implmind.server;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

/** 验证 Flyway V1 在真实 PostgreSQL + pgvector 上建出的表结构，与 ARCHITECTURE.md 第 6 节一致。 */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
@Transactional
class SchemaMigrationTest {

  private static final List<String> TABLES =
      List.of(
          "sys_user",
          "knowledge_base",
          "kb_member",
          "document",
          "ingest_task",
          "chunk",
          "conversation",
          "message",
          "feedback",
          "eval_case",
          "eval_run");

  @Autowired JdbcTemplate jdbc;

  @Test
  void allTablesExist() {
    List<String> actual =
        jdbc.queryForList(
            "SELECT table_name FROM information_schema.tables WHERE table_schema = 'public'",
            String.class);
    assertThat(actual).containsAll(TABLES);
  }

  @Test
  void chunkEmbeddingIs1024DimensionalAndIndexedWithHnswAndGin() {
    // pgvector 把维度存放在 atttypmod 中
    Integer dim =
        jdbc.queryForObject(
            "SELECT atttypmod FROM pg_attribute WHERE attrelid = 'chunk'::regclass AND attname = 'embedding'",
            Integer.class);
    assertThat(dim).isEqualTo(1024);

    String embeddingIndex =
        jdbc.queryForObject(
            "SELECT indexdef FROM pg_indexes WHERE indexname = 'idx_chunk_embedding'",
            String.class);
    assertThat(embeddingIndex).contains("USING hnsw").contains("vector_cosine_ops");

    String tsvIndex =
        jdbc.queryForObject(
            "SELECT indexdef FROM pg_indexes WHERE indexname = 'idx_chunk_tsv'", String.class);
    assertThat(tsvIndex).contains("USING gin");
  }

  @Test
  void everyTableHasCreatedAtAndUpdatedAt() {
    for (String table : TABLES) {
      List<String> columns =
          jdbc.queryForList(
              "SELECT column_name FROM information_schema.columns WHERE table_name = ?",
              String.class,
              table);
      assertThat(columns).as(table).contains("created_at", "updated_at");
    }
  }

  @Test
  void softDeleteColumnOnlyOnDocumentedTables() {
    List<String> withDeleted =
        jdbc.queryForList(
            "SELECT table_name FROM information_schema.columns WHERE column_name = 'deleted' AND table_schema = 'public'",
            String.class);
    assertThat(withDeleted).containsExactlyInAnyOrder("knowledge_base", "document", "conversation");
  }

  @Test
  void updatedAtTriggerFillsOnUpdate() {
    long userId = insertUser("alice");
    assertThat(
            jdbc.queryForObject(
                "SELECT updated_at FROM sys_user WHERE id = ?", Object.class, userId))
        .isNull();

    jdbc.update("UPDATE sys_user SET display_name = 'Alice 2' WHERE id = ?", userId);

    assertThat(
            jdbc.queryForObject(
                "SELECT updated_at FROM sys_user WHERE id = ?", Object.class, userId))
        .isNotNull();
  }

  @Test
  void duplicateDocumentHashInSameKbIsRejected() {
    long userId = insertUser("bob");
    long kbId = insertKb(userId, "kb1");
    insertDocument(kbId, userId, "hash-1", false);

    assertThatThrownBy(() -> insertDocument(kbId, userId, "hash-1", false))
        .isInstanceOf(DuplicateKeyException.class);
  }

  @Test
  void sameHashAllowedAfterSoftDeleteAndInOtherKb() {
    long userId = insertUser("carol");
    long kb1 = insertKb(userId, "kb1");
    long kb2 = insertKb(userId, "kb2");
    insertDocument(kb1, userId, "hash-1", true); // 已软删除
    insertDocument(kb1, userId, "hash-1", false); // 重新上传
    insertDocument(kb2, userId, "hash-1", false); // 另一个知识库

    Integer count = jdbc.queryForObject("SELECT count(*) FROM document", Integer.class);
    assertThat(count).isEqualTo(3);
  }

  @Test
  void duplicateChunkIndexInSameDocumentIsRejected() {
    long userId = insertUser("dave");
    long kbId = insertKb(userId, "kb1");
    long docId = insertDocument(kbId, userId, "hash-1", false);
    insertChunk(docId, kbId, 0, unitVector(0));

    assertThatThrownBy(() -> insertChunk(docId, kbId, 0, unitVector(1)))
        .isInstanceOf(DuplicateKeyException.class);
  }

  @Test
  void deleteKbTaskMayHaveNoDocId() {
    long userId = insertUser("erin");
    long kbId = insertKb(userId, "kb1");
    jdbc.update(
        "INSERT INTO ingest_task (doc_id, kb_id, action) VALUES (NULL, ?, 'delete_kb')", kbId);

    Integer count =
        jdbc.queryForObject(
            "SELECT count(*) FROM ingest_task WHERE doc_id IS NULL AND published_at IS NULL",
            Integer.class);
    assertThat(count).isEqualTo(1);
  }

  /** 文档 6 节的检索 SQL：必须能在该表结构上执行，且只返回 kbIds 范围内、未删除、READY 的文档切片。 */
  @Test
  void documentedRetrievalQueryFiltersByKbIdsAndDocumentState() {
    long userId = insertUser("frank");
    long kbA = insertKb(userId, "kb-a");
    long kbB = insertKb(userId, "kb-b");

    long docA = insertDocument(kbA, userId, "ha", false);
    long docB = insertDocument(kbB, userId, "hb", false);
    long docDeleted = insertDocument(kbA, userId, "hd", true);
    long docPending = insertDocument(kbA, userId, "hp", false);
    jdbc.update(
        "UPDATE document SET status = 'READY' WHERE id IN (?, ?, ?)", docA, docB, docDeleted);

    insertChunk(docA, kbA, 0, unitVector(0)); // 应命中
    insertChunk(docB, kbB, 0, unitVector(0)); // 其他知识库，无权限
    insertChunk(docDeleted, kbA, 0, unitVector(0)); // 文档已删除
    insertChunk(docPending, kbA, 0, unitVector(0)); // 文档未 READY

    jdbc.execute("SET LOCAL hnsw.iterative_scan = relaxed_order");
    jdbc.execute("SET LOCAL hnsw.ef_search = 100");

    List<Long> hitDocIds =
        jdbc.queryForList(
            """
            SELECT c.doc_id
            FROM chunk c
            JOIN document d ON d.id = c.doc_id AND d.deleted = false AND d.status = 'READY'
            WHERE c.kb_id = ANY(?::bigint[])
            ORDER BY c.embedding <=> ?::vector
            LIMIT 5
            """,
            Long.class,
            "{" + kbA + "}",
            unitVector(0));

    assertThat(hitDocIds).containsExactly(docA);
  }

  // ---------- 测试数据辅助 ----------

  private long insertUser(String username) {
    return jdbc.queryForObject(
        "INSERT INTO sys_user (username, password_hash, display_name) VALUES (?, 'x', ?) RETURNING id",
        Long.class,
        username,
        username);
  }

  private long insertKb(long createdBy, String name) {
    return jdbc.queryForObject(
        "INSERT INTO knowledge_base (name, created_by) VALUES (?, ?) RETURNING id",
        Long.class,
        name,
        createdBy);
  }

  private long insertDocument(long kbId, long uploadedBy, String hash, boolean deleted) {
    return jdbc.queryForObject(
        """
        INSERT INTO document (kb_id, file_name, file_type, file_size, file_hash, storage_path, uploaded_by, deleted)
        VALUES (?, 'a.md', 'md', 1, ?, '/x', ?, ?) RETURNING id
        """,
        Long.class,
        kbId,
        hash,
        uploadedBy,
        deleted);
  }

  private void insertChunk(long docId, long kbId, int index, String vector) {
    jdbc.update(
        """
        INSERT INTO chunk (doc_id, kb_id, chunk_index, content, char_count, embedding)
        VALUES (?, ?, ?, 'text', 4, ?::vector)
        """,
        docId,
        kbId,
        index,
        vector);
  }

  /** 1024 维单位向量文本，第 hot 维为 1。 */
  private static String unitVector(int hot) {
    return IntStream.range(0, 1024)
        .mapToObj(i -> i == hot ? "1" : "0")
        .collect(Collectors.joining(",", "[", "]"));
  }
}
