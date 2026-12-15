package com.implmind.server.document.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.implmind.server.common.exception.BusinessException;
import com.implmind.server.common.exception.ErrorCode;
import com.implmind.server.document.entity.Document;
import com.implmind.server.document.entity.IngestTask;
import com.implmind.server.document.mapper.ChunkMapper;
import com.implmind.server.document.mapper.DocumentMapper;
import com.implmind.server.document.mapper.IngestTaskMapper;
import com.implmind.server.kb.service.KbAccessService;
import com.implmind.server.security.AuthUser;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

/** 并发删除造成的竞争：只有用替身才能稳定地制造"两次查询之间文档没了"。 */
class DocumentServiceTest {

  private static final AuthUser ADMIN = new AuthUser(1, "root", "ROOT", null, "ADMIN");

  private DocumentMapper documents;
  private IngestTaskMapper tasks;
  private IngestPublisher publisher;
  private DocumentService service;
  private Document document;

  @BeforeEach
  void setUp() {
    documents = mock(DocumentMapper.class);
    tasks = mock(IngestTaskMapper.class);
    publisher = mock(IngestPublisher.class);
    PlatformTransactionManager txManager = mock(PlatformTransactionManager.class);
    when(txManager.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
    service =
        new DocumentService(
            documents,
            mock(ChunkMapper.class),
            tasks,
            mock(KbAccessService.class),
            mock(UploadStorage.class),
            publisher,
            txManager);

    document = new Document();
    document.setId(42L);
    document.setKbId(7L);
    document.setFileName("a.pdf");
    document.setFileType("pdf");
    document.setFileSize(10L);
    document.setUploadedBy(1L);
    document.setStatus("READY");
    document.setDeleted(false);
    when(documents.markPendingForReindex(42L)).thenReturn(1);
    doAnswer(
            invocation -> {
              invocation.<IngestTask>getArgument(0).setId(99L);
              return 1;
            })
        .when(tasks)
        .insert(any(IngestTask.class));
  }

  @Test
  void reindexTakesTheKnowledgeBaseFromTheDocumentItAlreadyLoaded() {
    // 第一次读到文档（权限检查），之后文档被别人删了：旧写法再按 id 查一次，得到 null 然后空指针
    when(documents.selectById(42L)).thenReturn(document, (Document) null);

    assertThatThrownBy(() -> service.reindex(ADMIN, 42L))
        .isInstanceOfSatisfying(
            BusinessException.class,
            e -> assertThat(e.errorCode()).isEqualTo(ErrorCode.DOCUMENT_NOT_FOUND));

    // 任务已经写入，消息照常投递（Worker 会发现"文档已被删除"并跳过），而不是丢在半路
    verify(publisher).publish(99L);
  }

  @Test
  void theNewTaskBelongsToTheDocumentsKnowledgeBase() {
    when(documents.selectById(42L)).thenReturn(document);
    var captured = org.mockito.ArgumentCaptor.forClass(IngestTask.class);

    service.reindex(ADMIN, 42L);

    verify(tasks).insert(captured.capture());
    assertThat(captured.getValue().getKbId()).isEqualTo(7L);
    assertThat(captured.getValue().getDocId()).isEqualTo(42L);
    assertThat(captured.getValue().getAction()).isEqualTo("reindex");
    verify(publisher).publish(99L);
  }

  @Test
  void nothingIsPublishedWhenTheDocumentIsNotInAStateThatAllowsReindexing() {
    when(documents.selectById(42L)).thenReturn(document);
    when(documents.markPendingForReindex(42L)).thenReturn(0);

    assertThatThrownBy(() -> service.reindex(ADMIN, 42L))
        .isInstanceOfSatisfying(
            BusinessException.class,
            e -> assertThat(e.errorCode()).isEqualTo(ErrorCode.DOCUMENT_BUSY));

    verify(publisher, never()).publish(anyLong());
  }
}
