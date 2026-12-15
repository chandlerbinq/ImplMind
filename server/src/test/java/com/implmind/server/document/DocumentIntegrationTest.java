package com.implmind.server.document;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.implmind.server.ApiTestSupport;
import com.implmind.server.TestFiles;
import com.implmind.server.document.dto.DocumentView;
import com.implmind.server.document.mapper.ChunkMapper;
import com.implmind.server.document.mapper.DocumentMapper;
import com.implmind.server.document.mapper.IngestTaskMapper;
import com.implmind.server.document.service.DocumentService;
import com.implmind.server.document.service.IngestCompensator;
import com.implmind.server.document.service.IngestPublisher;
import com.implmind.server.document.service.UploadStorage;
import com.implmind.server.kb.service.KbAccessService;
import com.implmind.server.security.AuthUser;
import com.jayway.jsonpath.JsonPath;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.util.FileSystemUtils;

/** 文档上传、查询、重新入库、删除，以及入库任务的投递和补偿（ADR 0012）。 */
class DocumentIntegrationTest extends ApiTestSupport {

  @Autowired UploadProperties upload;
  @Autowired IngestProperties ingest;
  @Autowired IngestCompensator compensator;
  @Autowired IngestPublisher publisher;
  @Autowired IngestTaskMapper tasks;
  @Autowired DocumentMapper documentMapper;
  @Autowired ChunkMapper chunkMapper;
  @Autowired KbAccessService access;
  @Autowired UploadStorage storage;
  @Autowired PlatformTransactionManager txManager;

  private long rootId;
  private long mgrId;
  private long viewerId;
  private long kb;
  private String admin;
  private String mgr;
  private String viewer;
  private String outsider;

  @BeforeEach
  void setUp() throws Exception {
    FileSystemUtils.deleteRecursively(upload.dir());
    rootId = createUser("root", PASSWORD, "ADMIN", true);
    mgrId = createUser("mgr", PASSWORD, "MEMBER", true);
    viewerId = createUser("viewer", PASSWORD, "MEMBER", true);
    createUser("outsider", PASSWORD, "MEMBER", true);
    kb = createKb("Main");
    addMember(kb, mgrId, "MANAGER");
    addMember(kb, viewerId, "VIEWER");
    admin = accessTokenOf("root", PASSWORD);
    mgr = accessTokenOf("mgr", PASSWORD);
    viewer = accessTokenOf("viewer", PASSWORD);
    outsider = accessTokenOf("outsider", PASSWORD);
  }

  // ------------------------------------------------------------------ 辅助

  private long createKb(String name) {
    return jdbc.queryForObject(
        "INSERT INTO knowledge_base (name, created_by) VALUES (?, ?) RETURNING id",
        Long.class,
        name,
        rootId);
  }

  private void addMember(long kbId, long userId, String role) {
    jdbc.update(
        "INSERT INTO kb_member (kb_id, user_id, role) VALUES (?, ?, ?)", kbId, userId, role);
  }

  private MvcResult uploadTo(String token, long kbId, String name, byte[] data) throws Exception {
    return send(
        multipart("/api/v1/kbs/" + kbId + "/documents")
            .file(new MockMultipartFile("file", name, "application/octet-stream", data)),
        token,
        null);
  }

  private MvcResult upload(String token, String name, byte[] data) throws Exception {
    return uploadTo(token, kb, name, data);
  }

  private static byte[] pdf(String marker) {
    return ("%PDF-1.4\n% " + marker + "\n%%EOF\n").getBytes(StandardCharsets.US_ASCII);
  }

  private long docIdOf(MvcResult upload) throws Exception {
    return Long.parseLong(read(upload, "$.data.document.id"));
  }

  private long uploadedDoc(String name, String marker) throws Exception {
    MvcResult result = upload(mgr, name, pdf(marker));
    assertThat(result.getResponse().getStatus()).as(body(result)).isEqualTo(200);
    return docIdOf(result);
  }

  private void setStatus(long docId, String status) {
    jdbc.update("UPDATE document SET status = ? WHERE id = ?", status, docId);
  }

  private long filesOnDisk() throws IOException {
    if (!Files.exists(upload.dir())) {
      return 0;
    }
    try (Stream<Path> files = Files.walk(upload.dir())) {
      return files.filter(Files::isRegularFile).count();
    }
  }

  private List<MapRecord<String, Object, Object>> stream() {
    List<MapRecord<String, Object, Object>> records =
        redis.opsForStream().range(ingest.stream(), Range.unbounded());
    return records == null ? List.of() : records;
  }

  private Map<Object, Object> onlyMessage() {
    assertThat(stream()).hasSize(1);
    return stream().get(0).getValue();
  }

  private MvcResult getDoc(String token, long id) throws Exception {
    return getWith("/api/v1/documents/" + id, token);
  }

  private MvcResult reindex(String token, long id) throws Exception {
    return send(post("/api/v1/documents/" + id + "/reindex"), token, null);
  }

  private MvcResult deleteDoc(String token, long id) throws Exception {
    return send(delete("/api/v1/documents/" + id), token, null);
  }

  private MvcResult listDocs(String token, long kbId, String query) throws Exception {
    return getWith("/api/v1/kbs/" + kbId + "/documents" + query, token);
  }

  private void insertChunks(long docId, int count) {
    for (int i = 0; i < count; i++) {
      jdbc.update(
          "INSERT INTO chunk (doc_id, kb_id, chunk_index, content, heading_path, page_no, char_count, embedding) "
              + "VALUES (?, ?, ?, ?, ?, ?, ?, array_fill(0.1::real, ARRAY[1024])::vector)",
          docId,
          kb,
          i,
          "内容 " + i,
          i == 0 ? null : "手册 > 第 " + i + " 章",
          i == 0 ? null : i,
          5);
    }
    jdbc.update("UPDATE document SET chunk_count = ? WHERE id = ?", count, docId);
  }

  // ------------------------------------------------------------------ 上传

  @Test
  void aManagerUploadsAPdfAndGetsTheDocumentAndTheTask() throws Exception {
    byte[] data = pdf("hello");

    MvcResult result = upload(mgr, "Install Guide.pdf", data);

    assertThat(result.getResponse().getStatus()).as(body(result)).isEqualTo(200);
    assertThat(read(result, "$.data.document.fileName")).isEqualTo("Install Guide.pdf");
    assertThat(read(result, "$.data.document.fileType")).isEqualTo("pdf");
    assertThat(read(result, "$.data.document.fileSize")).isEqualTo(Long.toString(data.length));
    assertThat(read(result, "$.data.document.status")).isEqualTo("PENDING");
    assertThat(read(result, "$.data.document.chunkCount")).isEqualTo("0");
    assertThat(read(result, "$.data.document.kbId")).isEqualTo(Long.toString(kb));
    assertThat(read(result, "$.data.document.uploadedBy")).isEqualTo(Long.toString(mgrId));
    assertThat(read(result, "$.data.document.createdAt")).isNotEqualTo("null");
    assertThat(read(result, "$.data.task.action")).isEqualTo("index");
    assertThat(read(result, "$.data.task.status")).isEqualTo("PENDING");
    Map<String, Object> document = JsonPath.read(body(result), "$.data.document");
    assertThat(document.keySet())
        .containsExactlyInAnyOrder(
            "id",
            "kbId",
            "fileName",
            "fileType",
            "fileSize",
            "status",
            "chunkCount",
            "errorMsg",
            "uploadedBy",
            "createdAt",
            "updatedAt");
    assertThat(body(result)).doesNotContain("storagePath").doesNotContain("fileHash");
  }

  @Test
  void theDocumentTaskAndFileAreStoredConsistently() throws Exception {
    byte[] data = pdf("consistency");
    MvcResult result = upload(mgr, "../../etc/Manual.PDF", data);
    long docId = docIdOf(result);

    Map<String, Object> row = jdbc.queryForMap("SELECT * FROM document WHERE id = ?", docId);
    String expectedHash =
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
    assertThat(row.get("file_name")).isEqualTo("Manual.PDF"); // 路径被去掉，只在数据库里
    assertThat(row.get("file_type")).isEqualTo("pdf");
    assertThat(row.get("file_hash")).isEqualTo(expectedHash);
    assertThat(row.get("status")).isEqualTo("PENDING");
    assertThat(row.get("uploaded_by")).isEqualTo(mgrId);
    String path = (String) row.get("storage_path");
    assertThat(path)
        .matches(kb + "/[0-9a-f-]{36}\\.pdf")
        .doesNotContain("Manual")
        .doesNotContain("etc");
    assertThat(Files.readAllBytes(upload.dir().resolve(path))).isEqualTo(data);
    assertThat(filesOnDisk()).isEqualTo(1);

    Map<String, Object> task = jdbc.queryForMap("SELECT * FROM ingest_task");
    assertThat(task.get("doc_id")).isEqualTo(docId);
    assertThat(task.get("kb_id")).isEqualTo(kb);
    assertThat(task.get("action")).isEqualTo("index");
    assertThat(task.get("status")).isEqualTo("PENDING");
    assertThat(task.get("attempts")).isEqualTo(0);
  }

  @Test
  void theTaskIsPublishedToTheStreamAndMarkedPublished() throws Exception {
    MvcResult result = upload(mgr, "a.pdf", pdf("publish"));
    long docId = docIdOf(result);

    Map<Object, Object> message = onlyMessage();
    Map<String, Object> row = jdbc.queryForMap("SELECT * FROM document WHERE id = ?", docId);
    Map<String, Object> task = jdbc.queryForMap("SELECT * FROM ingest_task");
    assertThat(message)
        .containsOnlyKeys("taskId", "action", "docId", "kbId", "filePath", "fileHash")
        .containsEntry("taskId", task.get("id").toString())
        .containsEntry("action", "index")
        .containsEntry("docId", Long.toString(docId))
        .containsEntry("kbId", Long.toString(kb))
        .containsEntry("filePath", row.get("storage_path"))
        .containsEntry("fileHash", row.get("file_hash"));
    assertThat(task.get("published_at")).isNotNull();
  }

  @Test
  void docxAndMarkdownAreAcceptedToo() throws Exception {
    MvcResult docx = upload(mgr, "a.docx", TestFiles.docx());
    MvcResult md = upload(mgr, "b.md", "# 标题\n\n正文".getBytes(StandardCharsets.UTF_8));
    assertThat(read(docx, "$.data.document.fileType")).isEqualTo("docx");
    assertThat(read(md, "$.data.document.fileType")).isEqualTo("md");
    assertThat(filesOnDisk()).isEqualTo(2);
  }

  @Test
  void anAdminMayUploadToAnyKnowledgeBase() throws Exception {
    MvcResult result = uploadTo(admin, kb, "a.pdf", pdf("admin"));
    assertThat(result.getResponse().getStatus()).isEqualTo(200);
    assertThat(read(result, "$.data.document.uploadedBy")).isEqualTo(Long.toString(rootId));
  }

  @Test
  void onlyAManagerMayUpload() throws Exception {
    assertError(upload(viewer, "a.pdf", pdf("v")), 403, 40301);
    assertError(upload(outsider, "a.pdf", pdf("o")), 403, 40301);
    assertError(upload(null, "a.pdf", pdf("n")), 401, 40101);
    assertError(uploadTo(mgr, 987_654_321L, "a.pdf", pdf("x")), 403, 40301); // 不暴露哪些 id 存在
    assertError(uploadTo(admin, 987_654_321L, "a.pdf", pdf("x")), 404, 40402);
    long other = createKb("Other");
    assertError(uploadTo(mgr, other, "a.pdf", pdf("x")), 403, 40301); // 别的库的 MANAGER 不行
    assertThat(filesOnDisk()).isZero();
    assertThat(jdbc.queryForObject("SELECT count(*) FROM document", Integer.class)).isZero();
    assertThat(stream()).isEmpty();
  }

  @Test
  void aWrongTypeOrExtensionIs41500AndLeavesNoTraceAnywhere() throws Exception {
    assertError(upload(mgr, "a.txt", pdf("t")), 415, 41500);
    assertError(upload(mgr, "a.pdf", "PNG data".getBytes()), 415, 41500);
    assertError(upload(mgr, "a.docx", TestFiles.zip("a.txt")), 415, 41500);
    assertError(upload(mgr, "a.md", new byte[] {'a', 0, 'b'}), 415, 41500);
    assertThat(filesOnDisk()).isZero();
    assertThat(jdbc.queryForObject("SELECT count(*) FROM document", Integer.class)).isZero();
    assertThat(jdbc.queryForObject("SELECT count(*) FROM ingest_task", Integer.class)).isZero();
    assertThat(stream()).isEmpty();
  }

  @Test
  void anEmptyFileAndAMissingNameAreBadRequests() throws Exception {
    assertThat(upload(mgr, "a.pdf", new byte[0]).getResponse().getStatus()).isEqualTo(400);
    assertThat(upload(mgr, "   ", pdf("x")).getResponse().getStatus()).isEqualTo(400);
    assertThat(upload(mgr, "名".repeat(253) + ".pdf", pdf("x")).getResponse().getStatus())
        .isEqualTo(400);
    assertThat(filesOnDisk()).isZero();
  }

  @Test
  void aRequestWithoutTheFilePartIs400AndAWrongContentTypeIs41501() throws Exception {
    MvcResult noPart = send(multipart("/api/v1/kbs/" + kb + "/documents"), mgr, null);
    assertThat(noPart.getResponse().getStatus()).isEqualTo(400);
    assertThat(read(noPart, "$.code")).isEqualTo("40001");

    MvcResult json = send(post("/api/v1/kbs/" + kb + "/documents"), mgr, Map.of("file", "x"));
    assertThat(json.getResponse().getStatus()).isEqualTo(415);
    assertThat(read(json, "$.code")).isEqualTo("41501");
  }

  @Test
  void theSameContentInTheSameKnowledgeBaseIs409EvenUnderAnotherName() throws Exception {
    assertThat(upload(mgr, "a.pdf", pdf("same")).getResponse().getStatus()).isEqualTo(200);

    MvcResult duplicate = upload(mgr, "renamed.pdf", pdf("same"));

    assertError(duplicate, 409, 40901);
    assertThat(filesOnDisk()).isEqualTo(1); // 被拒绝的那份没有留下
    assertThat(jdbc.queryForObject("SELECT count(*) FROM document", Integer.class)).isEqualTo(1);
    assertThat(stream()).hasSize(1);
  }

  @Test
  void theSameContentIsFineInAnotherKnowledgeBaseAndAfterTheFirstIsDeleted() throws Exception {
    long other = createKb("Other");
    addMember(other, mgrId, "MANAGER");
    mgr = accessTokenOf("mgr", PASSWORD); // 新建的成员关系在新的令牌里立刻可用（权限不放在令牌里）
    assertThat(uploadTo(mgr, kb, "a.pdf", pdf("same")).getResponse().getStatus()).isEqualTo(200);
    assertThat(uploadTo(mgr, other, "a.pdf", pdf("same")).getResponse().getStatus()).isEqualTo(200);

    long first = jdbc.queryForObject("SELECT id FROM document WHERE kb_id = ?", Long.class, kb);
    setStatus(first, "READY");
    assertThat(deleteDoc(mgr, first).getResponse().getStatus()).isEqualTo(200);

    assertThat(upload(mgr, "a.pdf", pdf("same")).getResponse().getStatus()).isEqualTo(200);
  }

  @Test
  void uploadingTheSameFileConcurrentlyKeepsExactlyOneDocumentAndOneFile() throws Exception {
    int attempts = 6;
    byte[] data = pdf("race");
    ExecutorService pool = Executors.newFixedThreadPool(attempts);
    CountDownLatch start = new CountDownLatch(1);
    List<Future<Integer>> results = new ArrayList<>();
    for (int i = 0; i < attempts; i++) {
      String name = "race" + i + ".pdf";
      results.add(
          pool.submit(() -> {
            start.await();
            return upload(mgr, name, data).getResponse().getStatus();
          }));
    }
    start.countDown();
    List<Integer> statuses = new ArrayList<>();
    for (Future<Integer> f : results) {
      statuses.add(f.get(60, TimeUnit.SECONDS));
    }
    pool.shutdown();

    assertThat(statuses).filteredOn(s -> s == 200).hasSize(1);
    assertThat(statuses).filteredOn(s -> s == 409).hasSize(attempts - 1);
    assertThat(jdbc.queryForObject("SELECT count(*) FROM document", Integer.class)).isEqualTo(1);
    assertThat(jdbc.queryForObject("SELECT count(*) FROM ingest_task", Integer.class)).isEqualTo(1);
    assertThat(filesOnDisk()).isEqualTo(1); // 输掉竞争的请求已经落盘的文件被清理了
    assertThat(stream()).hasSize(1);
  }

  // ------------------------------------------------------------------ 列表和详情

  @Test
  void membersListDocumentsNewestFirstWithPaging() throws Exception {
    for (int i = 1; i <= 5; i++) {
      uploadedDoc("doc" + i + ".pdf", "m" + i);
    }

    MvcResult page = listDocs(viewer, kb, "?page=1&size=2");

    assertThat(read(page, "$.data.total")).isEqualTo("5");
    assertThat(read(page, "$.data.page")).isEqualTo("1");
    assertThat(read(page, "$.data.size")).isEqualTo("2");
    assertThat(read(page, "$.data.items[0].fileName")).isEqualTo("doc5.pdf");
    assertThat(read(page, "$.data.items[1].fileName")).isEqualTo("doc4.pdf");
    assertThat(read(listDocs(viewer, kb, "?page=3&size=2"), "$.data.items[0].fileName"))
        .isEqualTo("doc1.pdf");
    assertThat(listDocs(admin, kb, "").getResponse().getStatus()).isEqualTo(200);
  }

  @Test
  void listShowsStatusChunkCountAndErrorMessage() throws Exception {
    long id = uploadedDoc("a.pdf", "status");
    jdbc.update("UPDATE document SET status = 'FAILED', error_msg = '文件无法解析' WHERE id = ?", id);

    MvcResult result = listDocs(viewer, kb, "");

    assertThat(read(result, "$.data.items[0].status")).isEqualTo("FAILED");
    assertThat(read(result, "$.data.items[0].errorMsg")).isEqualTo("文件无法解析");
  }

  @Test
  void deletedDocumentsAreNotListedAndOtherKnowledgeBasesAreNotMixedIn() throws Exception {
    uploadedDoc("a.pdf", "keep");
    long gone = uploadedDoc("b.pdf", "gone");
    jdbc.update("UPDATE document SET deleted = true WHERE id = ?", gone);
    long other = createKb("Other");
    jdbc.update(
        "INSERT INTO document (kb_id, file_name, file_type, file_size, file_hash, storage_path, uploaded_by) "
            + "VALUES (?, 'other.pdf', 'pdf', 1, repeat('a', 64), 'x/y.pdf', ?)",
        other,
        rootId);

    MvcResult result = listDocs(admin, kb, "");

    assertThat(read(result, "$.data.total")).isEqualTo("1");
    assertThat(read(result, "$.data.items[0].fileName")).isEqualTo("a.pdf");
  }

  @Test
  void outsidersAndUnknownKnowledgeBasesCannotBeListed() throws Exception {
    assertError(listDocs(outsider, kb, ""), 403, 40301);
    assertError(listDocs(mgr, 987_654_321L, ""), 403, 40301);
    assertError(listDocs(admin, 987_654_321L, ""), 404, 40402);
    assertError(listDocs(null, kb, ""), 401, 40101);
    assertThat(listDocs(mgr, kb, "?size=101").getResponse().getStatus()).isEqualTo(400);
    assertThat(listDocs(mgr, kb, "?page=0").getResponse().getStatus()).isEqualTo(400);
  }

  @Test
  void detailIsVisibleToMembersAndHidesInternalFields() throws Exception {
    long id = uploadedDoc("a.pdf", "detail");

    for (String token : List.of(viewer, mgr, admin)) {
      MvcResult result = getDoc(token, id);
      assertThat(result.getResponse().getStatus()).isEqualTo(200);
      assertThat(read(result, "$.data.id")).isEqualTo(Long.toString(id));
      assertThat(body(result)).doesNotContain("storagePath").doesNotContain("fileHash");
    }
  }

  @Test
  void aMemberCannotTellAMissingDocumentFromOneInAnotherKnowledgeBase() throws Exception {
    long id = uploadedDoc("a.pdf", "oracle");

    MvcResult forbidden = getDoc(outsider, id);
    MvcResult missing = getDoc(outsider, 987_654_321L);

    assertError(forbidden, 403, 40301);
    assertError(missing, 403, 40301);
    assertThat(read(missing, "$.message")).isEqualTo(read(forbidden, "$.message"));
    assertError(getDoc(admin, 987_654_321L), 404, 40401);
    assertError(getDoc(null, id), 401, 40101);
  }

  @Test
  void aDeletedDocumentIsGoneForEveryone() throws Exception {
    long id = uploadedDoc("a.pdf", "deleted");
    jdbc.update("UPDATE document SET deleted = true WHERE id = ?", id);
    assertError(getDoc(admin, id), 404, 40401);
    assertError(getDoc(mgr, id), 403, 40301);
  }

  @Test
  void aDocumentOfADeletedKnowledgeBaseIsNotReachable() throws Exception {
    long id = uploadedDoc("a.pdf", "kbgone");
    // 走接口删除：它会让成员的权限缓存失效；直接改库不会（缓存最多保留 10 分钟）
    assertThat(send(delete("/api/v1/kbs/" + kb), admin, null).getResponse().getStatus())
        .isEqualTo(200);
    assertError(getDoc(mgr, id), 403, 40301);
    assertError(getDoc(admin, id), 404, 40402);
  }

  // ------------------------------------------------------------------ 切片

  @Test
  void aManagerSeesTheChunksInOrderWithoutVectors() throws Exception {
    long id = uploadedDoc("a.pdf", "chunks");
    insertChunks(id, 5);

    MvcResult result = getWith("/api/v1/documents/" + id + "/chunks?page=1&size=3", mgr);

    assertThat(result.getResponse().getStatus()).isEqualTo(200);
    assertThat(read(result, "$.data.total")).isEqualTo("5");
    assertThat(JsonPath.<List<?>>read(body(result), "$.data.items")).hasSize(3);
    assertThat(read(result, "$.data.items[0].chunkIndex")).isEqualTo("0");
    assertThat(read(result, "$.data.items[0].content")).isEqualTo("内容 0");
    assertThat(read(result, "$.data.items[0].headingPath")).isEqualTo("null");
    assertThat(read(result, "$.data.items[1].headingPath")).isEqualTo("手册 > 第 1 章");
    assertThat(read(result, "$.data.items[1].pageNo")).isEqualTo("1");
    assertThat(read(result, "$.data.items[2].chunkIndex")).isEqualTo("2");
    Map<String, Object> item = JsonPath.read(body(result), "$.data.items[0]");
    assertThat(item.keySet())
        .containsExactlyInAnyOrder(
            "id", "chunkIndex", "content", "headingPath", "pageNo", "charCount");
    assertThat(item.get("id")).isInstanceOf(String.class);
    assertThat(
            read(
                getWith("/api/v1/documents/" + id + "/chunks?page=2&size=3", mgr),
                "$.data.items[0].chunkIndex"))
        .isEqualTo("3");
  }

  @Test
  void chunksAreForManagersOnly() throws Exception {
    long id = uploadedDoc("a.pdf", "chunks2");
    insertChunks(id, 1);
    assertError(getWith("/api/v1/documents/" + id + "/chunks", viewer), 403, 40301);
    assertError(getWith("/api/v1/documents/" + id + "/chunks", outsider), 403, 40301);
    assertError(getWith("/api/v1/documents/987654321/chunks", admin), 404, 40401);
    assertThat(getWith("/api/v1/documents/" + id + "/chunks", admin).getResponse().getStatus())
        .isEqualTo(200);
    assertThat(getWith("/api/v1/documents/" + id + "/chunks?size=0", mgr).getResponse().getStatus())
        .isEqualTo(400);
  }

  // ------------------------------------------------------------------ 重新入库

  @Test
  void reindexingAReadyDocumentQueuesAndPublishesAReindexTask() throws Exception {
    long id = uploadedDoc("a.pdf", "reindex");
    setStatus(id, "READY");
    jdbc.update("UPDATE document SET error_msg = 'old error' WHERE id = ?", id);
    redis.delete(ingest.stream());

    MvcResult result = reindex(mgr, id);

    assertThat(result.getResponse().getStatus()).isEqualTo(200);
    assertThat(read(result, "$.data.status")).isEqualTo("PENDING");
    assertThat(read(result, "$.data.errorMsg")).isEqualTo("null");
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM ingest_task WHERE action = 'reindex'", Integer.class))
        .isEqualTo(1);
    Map<Object, Object> message = onlyMessage();
    assertThat(message)
        .containsEntry("action", "reindex")
        .containsEntry("docId", Long.toString(id));
    assertThat(message).containsKeys("filePath", "fileHash");
    assertThat(
            jdbc.queryForObject(
                "SELECT published_at IS NOT NULL FROM ingest_task WHERE action = 'reindex'",
                Boolean.class))
        .isTrue();
  }

  @Test
  void theReindexResponseShowsTheCommittedStateEvenWhenAWorkerPicksTheTaskUpFirst()
      throws Exception {
    // 真实环境里，Python 的 Worker 在毫秒内就会认领任务并把文档改成 PROCESSING，
    // 有时比 Java 读取并返回文档还快（真实冒烟时遇到过）。响应应当是确定的：提交那一刻的状态
    long id = uploadedDoc("a.pdf", "race");
    setStatus(id, "READY");
    IngestPublisher workerThatIsQuickerThanTheResponse =
        new IngestPublisher(redis, tasks, documentMapper, ingest) {
          @Override
          public boolean publish(long taskId) {
            jdbc.update("UPDATE document SET status = 'PROCESSING' WHERE id = ?", id);
            return true;
          }
        };
    DocumentService service =
        new DocumentService(
            documentMapper,
            chunkMapper,
            tasks,
            access,
            storage,
            workerThatIsQuickerThanTheResponse,
            txManager);

    DocumentView view = service.reindex(new AuthUser(rootId, "root", "ROOT", null, "ADMIN"), id);

    assertThat(view.status()).isEqualTo("PENDING");
    assertThat(jdbc.queryForObject("SELECT status FROM document WHERE id = ?", String.class, id))
        .isEqualTo("PROCESSING");
  }

  @Test
  void aFailedDocumentCanBeReindexed() throws Exception {
    long id = uploadedDoc("a.pdf", "failed");
    jdbc.update("UPDATE document SET status = 'FAILED', error_msg = '解析失败' WHERE id = ?", id);
    assertThat(reindex(admin, id).getResponse().getStatus()).isEqualTo(200);
    assertThat(jdbc.queryForObject("SELECT error_msg FROM document WHERE id = ?", String.class, id))
        .isNull();
  }

  @Test
  void aBusyDocumentCannotBeReindexedOrDeleted() throws Exception {
    long id = uploadedDoc("a.pdf", "busy");
    for (String status : List.of("PENDING", "PROCESSING")) {
      setStatus(id, status);
      assertError(reindex(mgr, id), 409, 40902);
      assertError(deleteDoc(mgr, id), 409, 40902);
    }
    // 没有创建多余的任务，文件也还在
    assertThat(jdbc.queryForObject("SELECT count(*) FROM ingest_task", Integer.class)).isEqualTo(1);
    assertThat(jdbc.queryForObject("SELECT deleted FROM document WHERE id = ?", Boolean.class, id))
        .isFalse();
    assertThat(filesOnDisk()).isEqualTo(1);
  }

  @Test
  void onlyAManagerMayReindexOrDelete() throws Exception {
    long id = uploadedDoc("a.pdf", "auth");
    setStatus(id, "READY");
    for (String token : List.of(viewer, outsider)) {
      assertError(reindex(token, id), 403, 40301);
      assertError(deleteDoc(token, id), 403, 40301);
    }
    assertError(reindex(null, id), 401, 40101);
    assertError(deleteDoc(null, id), 401, 40101);
    assertError(reindex(admin, 987_654_321L), 404, 40401);
    assertError(deleteDoc(admin, 987_654_321L), 404, 40401);
    assertError(reindex(mgr, 987_654_321L), 403, 40301);
    assertThat(jdbc.queryForObject("SELECT status FROM document WHERE id = ?", String.class, id))
        .isEqualTo("READY");
  }

  @Test
  void reindexingTheSameDocumentConcurrentlyQueuesExactlyOneTask() throws Exception {
    long id = uploadedDoc("a.pdf", "reindexrace");
    setStatus(id, "READY");
    int attempts = 5;
    ExecutorService pool = Executors.newFixedThreadPool(attempts);
    CountDownLatch start = new CountDownLatch(1);
    List<Future<Integer>> results = new ArrayList<>();
    for (int i = 0; i < attempts; i++) {
      results.add(
          pool.submit(() -> {
            start.await();
            return reindex(mgr, id).getResponse().getStatus();
          }));
    }
    start.countDown();
    List<Integer> statuses = new ArrayList<>();
    for (Future<Integer> f : results) {
      statuses.add(f.get(60, TimeUnit.SECONDS));
    }
    pool.shutdown();

    assertThat(statuses).filteredOn(s -> s == 200).hasSize(1);
    assertThat(statuses).filteredOn(s -> s == 409).hasSize(attempts - 1);
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM ingest_task WHERE action = 'reindex'", Integer.class))
        .isEqualTo(1);
  }

  // ------------------------------------------------------------------ 删除

  @Test
  void deletingAReadyDocumentSoftDeletesRemovesTheFileAndQueuesCleanup() throws Exception {
    long id = uploadedDoc("a.pdf", "delete");
    setStatus(id, "READY");
    insertChunks(id, 3);
    redis.delete(ingest.stream());

    assertThat(deleteDoc(mgr, id).getResponse().getStatus()).isEqualTo(200);

    assertThat(jdbc.queryForObject("SELECT deleted FROM document WHERE id = ?", Boolean.class, id))
        .isTrue();
    assertThat(filesOnDisk()).isZero();
    // 切片由 Python 的 Worker 异步清理，Java 不动它们
    assertThat(
            jdbc.queryForObject("SELECT count(*) FROM chunk WHERE doc_id = ?", Integer.class, id))
        .isEqualTo(3);
    Map<String, Object> task =
        jdbc.queryForMap("SELECT * FROM ingest_task WHERE action = 'delete_doc'");
    assertThat(task.get("doc_id")).isEqualTo(id);
    assertThat(task.get("kb_id")).isEqualTo(kb);
    assertThat(task.get("status")).isEqualTo("PENDING");
    assertThat(task.get("published_at")).isNotNull();
    assertThat(onlyMessage())
        .containsOnlyKeys("taskId", "action", "docId", "kbId") // 删除消息不带文件路径和哈希
        .containsEntry("action", "delete_doc")
        .containsEntry("docId", Long.toString(id));
    assertThat(listDocs(mgr, kb, "").getResponse().getContentAsString(StandardCharsets.UTF_8))
        .contains("\"total\":0");
    assertError(getDoc(admin, id), 404, 40401);
    assertError(deleteDoc(admin, id), 404, 40401); // 再删一次
  }

  @Test
  void aFailedDocumentCanBeDeletedAndTheSameFileUploadedAgain() throws Exception {
    long id = uploadedDoc("a.pdf", "again");
    setStatus(id, "FAILED");
    assertThat(deleteDoc(mgr, id).getResponse().getStatus()).isEqualTo(200);
    assertThat(upload(mgr, "a.pdf", pdf("again")).getResponse().getStatus()).isEqualTo(200);
  }

  @Test
  void deletingTheSameDocumentConcurrentlySucceedsOnce() throws Exception {
    long id = uploadedDoc("a.pdf", "deleterace");
    setStatus(id, "READY");
    int attempts = 5;
    ExecutorService pool = Executors.newFixedThreadPool(attempts);
    CountDownLatch start = new CountDownLatch(1);
    List<Future<Integer>> results = new ArrayList<>();
    for (int i = 0; i < attempts; i++) {
      results.add(
          pool.submit(() -> {
            start.await();
            return deleteDoc(mgr, id).getResponse().getStatus();
          }));
    }
    start.countDown();
    List<Integer> statuses = new ArrayList<>();
    for (Future<Integer> f : results) {
      statuses.add(f.get(60, TimeUnit.SECONDS));
    }
    pool.shutdown();

    assertThat(statuses).filteredOn(s -> s == 200).hasSize(1);
    assertThat(statuses).filteredOn(s -> s != 200).allMatch(s -> s == 403 || s == 404 || s == 409);
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM ingest_task WHERE action = 'delete_doc'", Integer.class))
        .isEqualTo(1);
  }

  @Test
  void deletingAKnowledgeBasePublishesItsCleanupTask() throws Exception {
    MvcResult result = send(delete("/api/v1/kbs/" + kb), admin, null);
    assertThat(result.getResponse().getStatus()).isEqualTo(200);

    assertThat(onlyMessage())
        .containsOnlyKeys("taskId", "action", "kbId")
        .containsEntry("action", "delete_kb")
        .containsEntry("kbId", Long.toString(kb));
    assertThat(
            jdbc.queryForObject(
                "SELECT published_at IS NOT NULL FROM ingest_task WHERE action = 'delete_kb'",
                Boolean.class))
        .isTrue();
  }

  @Test
  void deletingAKnowledgeBaseKeepsTheUploadedFiles() throws Exception {
    uploadedDoc("a.pdf", "keepfiles");
    send(delete("/api/v1/kbs/" + kb), admin, null);
    assertThat(filesOnDisk()).isEqualTo(1); // 知识库是软删除，保留文件才有可能恢复
  }

  // ------------------------------------------------------------------ 投递失败和补偿

  @Test
  void whenTheStreamIsUnavailableTheUploadStillSucceedsAndTheTaskStaysUnpublished()
      throws Exception {
    redis.opsForValue().set(ingest.stream(), "not a stream"); // XADD 会因类型错误而失败

    MvcResult result = upload(mgr, "a.pdf", pdf("offline"));

    assertThat(result.getResponse().getStatus()).isEqualTo(200);
    assertThat(jdbc.queryForObject("SELECT published_at IS NULL FROM ingest_task", Boolean.class))
        .isTrue();
  }

  private long insertTask(String action, long docId, String status, String age, boolean published) {
    return jdbc.queryForObject(
        "INSERT INTO ingest_task (doc_id, kb_id, action, status, created_at, published_at) "
            + "VALUES (?, ?, ?, ?, now() - ?::interval, "
            + (published ? "now()" : "NULL")
            + ") RETURNING id",
        Long.class,
        docId,
        kb,
        action,
        status,
        age);
  }

  @Test
  void compensationPublishesOnlyOldEnoughUnpublishedPendingTasks() throws Exception {
    long doc = uploadedDoc("a.pdf", "comp");
    redis.delete(ingest.stream());
    jdbc.update("UPDATE ingest_task SET published_at = NULL");
    long old1 = insertTask("reindex", doc, "PENDING", "2 minutes", false);
    long old2 = insertTask("delete_doc", doc, "PENDING", "10 minutes", false);
    long tooYoung = insertTask("reindex", doc, "PENDING", "10 seconds", false);
    long alreadyPublished = insertTask("reindex", doc, "PENDING", "5 minutes", true);
    long processing = insertTask("reindex", doc, "PROCESSING", "5 minutes", false);
    long finished = insertTask("reindex", doc, "SUCCEEDED", "5 minutes", false);
    long originalUpload =
        jdbc.queryForObject("SELECT id FROM ingest_task WHERE action = 'index'", Long.class);
    jdbc.update(
        "UPDATE ingest_task SET created_at = now() - interval '1 hour' WHERE id = ?",
        originalUpload);

    int published = compensator.republishPending();

    assertThat(published).isEqualTo(3); // 上传时的 index 任务、old1、old2
    assertThat(stream())
        .extracting(r -> r.getValue().get("taskId"))
        .containsExactlyInAnyOrder(
            Long.toString(originalUpload), Long.toString(old1), Long.toString(old2));
    for (long id : List.of(originalUpload, old1, old2)) {
      assertThat(
              jdbc.queryForObject(
                  "SELECT published_at IS NOT NULL FROM ingest_task WHERE id = ?",
                  Boolean.class,
                  id))
          .isTrue();
    }
    for (long id : List.of(tooYoung, processing, finished)) {
      assertThat(
              jdbc.queryForObject(
                  "SELECT published_at IS NULL FROM ingest_task WHERE id = ?", Boolean.class, id))
          .isTrue();
    }
    assertThat(alreadyPublished).isPositive();
    assertThat(compensator.republishPending()).isZero(); // 第二次什么都不用做
    assertThat(stream()).hasSize(3);
  }

  // ------------------------------------------------------------------ 投递之后消息丢了（ADR 0016 I5）

  /** 已经投递（published_at 是过去的某个时间）、仍是 PENDING 的任务。 */
  private long insertPublishedTask(
      String action, long docId, String status, String publishedAgo, String createdAgo) {
    return jdbc.queryForObject(
        "INSERT INTO ingest_task (doc_id, kb_id, action, status, created_at, published_at) "
            + "VALUES (?, ?, ?, ?, now() - ?::interval, now() - ?::interval) RETURNING id",
        Long.class,
        docId,
        kb,
        action,
        status,
        createdAgo,
        publishedAgo);
  }

  @Test
  void aTaskWhoseMessageWasLostAfterPublishingIsRepublishedAndNotAgainRightAfter()
      throws Exception {
    long doc = uploadedDoc("a.pdf", "lost");
    jdbc.update("DELETE FROM ingest_task");
    redis.delete(ingest.stream());
    long lost = insertPublishedTask("reindex", doc, "PENDING", "31 minutes", "40 minutes");

    assertThat(compensator.republishPending()).isEqualTo(1);

    assertThat(stream())
        .extracting(r -> r.getValue().get("taskId"))
        .containsExactly(Long.toString(lost));
    // 投递时间被刷新：不会每一轮补偿都再投一次
    assertThat(
            jdbc.queryForObject(
                "SELECT published_at > now() - interval '1 minute' FROM ingest_task WHERE id = ?",
                Boolean.class,
                lost))
        .isTrue();
    assertThat(compensator.republishPending()).isZero();
    assertThat(stream()).hasSize(1);
  }

  @Test
  void aFailedRepublishOfALostTaskIsNeitherCountedNorRefreshed() throws Exception {
    long doc = uploadedDoc("a.pdf", "lostfail");
    jdbc.update("DELETE FROM ingest_task");
    redis.delete(ingest.stream());
    long lost = insertPublishedTask("reindex", doc, "PENDING", "45 minutes", "50 minutes");
    redis.opsForValue().set(ingest.stream(), "not a stream"); // XADD 会失败

    assertThat(compensator.republishPending()).isZero();

    // 没投成就不能刷新投递时间，否则这个任务要再等 30 分钟才有下一次机会
    assertThat(
            jdbc.queryForObject(
                "SELECT published_at < now() - interval '40 minutes' FROM ingest_task WHERE id = ?",
                Boolean.class,
                lost))
        .isTrue();

    redis.delete(ingest.stream()); // Redis 恢复
    assertThat(compensator.republishPending()).isEqualTo(1);
    assertThat(stream())
        .extracting(r -> r.getValue().get("taskId"))
        .containsExactly(Long.toString(lost));
  }

  @Test
  void onlyTasksThatAreStillPendingAndOldEnoughAreRepublishedAfterPublishing() throws Exception {
    long doc = uploadedDoc("a.pdf", "lostmix");
    jdbc.update("DELETE FROM ingest_task");
    redis.delete(ingest.stream());
    long lost = insertPublishedTask("reindex", doc, "PENDING", "45 minutes", "50 minutes");
    long recentlyPublished =
        insertPublishedTask("reindex", doc, "PENDING", "5 minutes", "50 minutes");
    long claimed = insertPublishedTask("reindex", doc, "PROCESSING", "45 minutes", "50 minutes");
    long done = insertPublishedTask("reindex", doc, "SUCCEEDED", "45 minutes", "50 minutes");
    long failed = insertPublishedTask("reindex", doc, "FAILED", "45 minutes", "50 minutes");

    assertThat(compensator.republishPending()).isEqualTo(1);

    assertThat(stream())
        .extracting(r -> r.getValue().get("taskId"))
        .containsExactly(Long.toString(lost));
    assertThat(List.of(recentlyPublished, claimed, done, failed)).doesNotContain(lost);
    // 没被重投的，投递时间原样保留
    assertThat(
            jdbc.queryForObject(
                "SELECT published_at < now() - interval '4 minutes' FROM ingest_task WHERE id = ?",
                Boolean.class,
                recentlyPublished))
        .isTrue();
  }

  @Test
  void theWaitBeforeRepublishingComesFromTheConfiguration() throws Exception {
    long doc = uploadedDoc("a.pdf", "waitconfig");
    jdbc.update("DELETE FROM ingest_task");
    redis.delete(ingest.stream());
    insertPublishedTask("reindex", doc, "PENDING", "10 minutes", "20 minutes");
    IngestProperties impatient =
        new IngestProperties(
            ingest.stream(),
            100,
            ingest.compensationInterval(),
            ingest.compensationMinAge(),
            100,
            Duration.ofMinutes(5));

    assertThat(compensator.republishPending()).as("默认 30 分钟").isZero();
    assertThat(new IngestCompensator(tasks, publisher, impatient).republishPending())
        .as("5 分钟")
        .isEqualTo(1);
  }

  @Test
  void unpublishedTasksComeFirstAndBothKindsShareTheBatch() throws Exception {
    long doc = uploadedDoc("a.pdf", "sharedbatch");
    jdbc.update("DELETE FROM ingest_task");
    redis.delete(ingest.stream());
    long unpublished = insertTask("reindex", doc, "PENDING", "5 minutes", false);
    long lost1 = insertPublishedTask("reindex", doc, "PENDING", "45 minutes", "50 minutes");
    long lost2 = insertPublishedTask("reindex", doc, "PENDING", "46 minutes", "50 minutes");
    IngestProperties two =
        new IngestProperties(
            ingest.stream(),
            100,
            ingest.compensationInterval(),
            ingest.compensationMinAge(),
            2,
            ingest.republishAfter());
    IngestCompensator limited = new IngestCompensator(tasks, publisher, two);

    assertThat(limited.republishPending()).isEqualTo(2); // 一个没投递的 + 一个丢了的，合计不超过 2
    assertThat(stream())
        .extracting(r -> r.getValue().get("taskId"))
        .containsExactlyInAnyOrder(Long.toString(unpublished), Long.toString(lost1));
    assertThat(limited.republishPending()).isEqualTo(1); // 剩下的一个下一轮再投
    assertThat(limited.republishPending()).isZero();
    assertThat(lost2).isPositive();
  }

  @Test
  void aFullBatchOfUnpublishedTasksLeavesNoRoomForLostOnes() throws Exception {
    long doc = uploadedDoc("a.pdf", "fullbatch");
    jdbc.update("DELETE FROM ingest_task");
    redis.delete(ingest.stream());
    long first = insertTask("reindex", doc, "PENDING", "6 minutes", false);
    long second = insertTask("reindex", doc, "PENDING", "5 minutes", false);
    long lost = insertPublishedTask("reindex", doc, "PENDING", "45 minutes", "50 minutes");
    IngestProperties two =
        new IngestProperties(
            ingest.stream(),
            100,
            ingest.compensationInterval(),
            ingest.compensationMinAge(),
            2,
            ingest.republishAfter());
    IngestCompensator limited = new IngestCompensator(tasks, publisher, two);

    assertThat(limited.republishPending()).isEqualTo(2);
    assertThat(stream())
        .extracting(r -> r.getValue().get("taskId"))
        .as("没投递的已经占满一轮，丢了的那个这一轮不投")
        .containsExactlyInAnyOrder(Long.toString(first), Long.toString(second));

    assertThat(limited.republishPending()).as("下一轮才轮到丢了的那个").isEqualTo(1);
    assertThat(stream()).extracting(r -> r.getValue().get("taskId")).contains(Long.toString(lost));
  }

  @Test
  void lostTasksAreFoundOldestFirstUpToTheLimit() throws Exception {
    long doc = uploadedDoc("a.pdf", "lostorder");
    jdbc.update("DELETE FROM ingest_task");
    long a = insertPublishedTask("reindex", doc, "PENDING", "40 minutes", "50 minutes");
    long b = insertPublishedTask("reindex", doc, "PENDING", "50 minutes", "60 minutes");
    long c = insertPublishedTask("reindex", doc, "PENDING", "20 minutes", "60 minutes");

    assertThat(tasks.findPublishedButStillPending(1800, 2))
        .extracting(t -> t.getId())
        .containsExactly(a, b);
    assertThat(tasks.findPublishedButStillPending(1800, 10))
        .extracting(t -> t.getId())
        .containsExactly(a, b);
    assertThat(tasks.findPublishedButStillPending(600, 10))
        .extracting(t -> t.getId())
        .containsExactly(a, b, c);
    assertThat(tasks.findPublishedButStillPending(3000, 10))
        .extracting(t -> t.getId())
        .containsExactly(b);
  }

  @Test
  void refreshingThePublishTimeOnlyTouchesPendingTasks() throws Exception {
    long doc = uploadedDoc("a.pdf", "refreshonly");
    jdbc.update("DELETE FROM ingest_task");
    long pending = insertPublishedTask("reindex", doc, "PENDING", "45 minutes", "50 minutes");
    long claimed = insertPublishedTask("reindex", doc, "PROCESSING", "45 minutes", "50 minutes");

    assertThat(tasks.refreshPublishedAt(pending)).isEqualTo(1);
    assertThat(tasks.refreshPublishedAt(claimed)).isZero();
  }

  @Test
  void unpublishedTasksAreFoundOldestFirstUpToTheBatchSize() throws Exception {
    long doc = uploadedDoc("a.pdf", "batch");
    jdbc.update("DELETE FROM ingest_task");
    long a = insertTask("reindex", doc, "PENDING", "5 minutes", false);
    long b = insertTask("reindex", doc, "PENDING", "9 minutes", false);
    long c = insertTask("reindex", doc, "PENDING", "7 minutes", false);

    assertThat(tasks.findUnpublished(60, 2)).extracting(t -> t.getId()).containsExactly(a, b);
    assertThat(tasks.findUnpublished(60, 10)).extracting(t -> t.getId()).containsExactly(a, b, c);
    assertThat(tasks.findUnpublished(480, 10)).extracting(t -> t.getId()).containsExactly(b);
  }

  @Test
  void theScheduledEntryPointNeverLetsAnExceptionEscape() throws Exception {
    // 抛出去会让整个定时调度停下来
    IngestTaskMapper broken = mock(IngestTaskMapper.class);
    when(broken.findUnpublished(anyDouble(), anyInt()))
        .thenThrow(new DataAccessResourceFailureException("db down"));
    IngestCompensator compensator = new IngestCompensator(broken, publisher, ingest);

    compensator.run();

    assertThatThrownBy(compensator::republishPending)
        .isInstanceOf(DataAccessResourceFailureException.class);
  }

  @Test
  void compensationPublishesAtMostTheConfiguredBatchPerRun() throws Exception {
    long doc = uploadedDoc("a.pdf", "batchsize");
    jdbc.update("DELETE FROM ingest_task");
    redis.delete(ingest.stream());
    for (int i = 0; i < 3; i++) {
      insertTask("reindex", doc, "PENDING", "5 minutes", false);
    }
    IngestProperties small =
        new IngestProperties(
            ingest.stream(),
            100,
            ingest.compensationInterval(),
            ingest.compensationMinAge(),
            2,
            ingest.republishAfter());
    IngestCompensator limited = new IngestCompensator(tasks, publisher, small);

    assertThat(limited.republishPending()).isEqualTo(2);
    assertThat(stream()).hasSize(2);
    assertThat(limited.republishPending()).isEqualTo(1); // 剩下的下一轮再投
    assertThat(limited.republishPending()).isZero();
  }

  @Test
  void markingATaskPublishedNeverRewritesTheFirstPublishTime() throws Exception {
    long doc = uploadedDoc("a.pdf", "firsttime");
    long id = jdbc.queryForObject("SELECT id FROM ingest_task", Long.class);
    jdbc.update("UPDATE ingest_task SET published_at = '2020-01-01T00:00:00Z' WHERE id = ?", id);

    assertThat(tasks.markPublished(id)).isZero();

    assertThat(
            jdbc.queryForObject(
                "SELECT extract(year FROM published_at)::int FROM ingest_task WHERE id = ?",
                Integer.class,
                id))
        .isEqualTo(2020);
    assertThat(doc).isPositive();
  }

  @Test
  void aTaskForAMissingDocumentStillGetsPublishedWithoutFileFields() throws Exception {
    long doc = uploadedDoc("a.pdf", "ghost");
    redis.delete(ingest.stream());
    jdbc.update(
        "UPDATE ingest_task SET published_at = NULL, created_at = now() - interval '5 minutes'");
    jdbc.update("UPDATE document SET deleted = true WHERE id = ?", doc);

    assertThat(compensator.republishPending()).isEqualTo(1);

    // 文档已被软删除，但仍然可以读到登记的路径和哈希，由 Worker 判断"文档已被删除"
    assertThat(onlyMessage()).containsKeys("filePath", "fileHash");
  }

  @Test
  void aFailedCompensationRunDoesNotThrowAndKeepsTheTaskForTheNextRun() throws Exception {
    long doc = uploadedDoc("a.pdf", "retry");
    redis.delete(ingest.stream());
    jdbc.update(
        "UPDATE ingest_task SET published_at = NULL, created_at = now() - interval '5 minutes'");
    redis.opsForValue().set(ingest.stream(), "not a stream");

    assertThat(compensator.republishPending()).isZero();
    compensator.run(); // 定时入口不抛异常
    assertThat(jdbc.queryForObject("SELECT published_at IS NULL FROM ingest_task", Boolean.class))
        .isTrue();

    redis.delete(ingest.stream()); // Redis 恢复
    assertThat(compensator.republishPending()).isEqualTo(1);
    assertThat(doc).isPositive();
  }
}
