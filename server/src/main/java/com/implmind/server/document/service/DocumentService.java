package com.implmind.server.document.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.implmind.server.common.exception.BusinessException;
import com.implmind.server.common.exception.ErrorCode;
import com.implmind.server.common.response.PageResponse;
import com.implmind.server.document.dto.ChunkView;
import com.implmind.server.document.dto.DocumentView;
import com.implmind.server.document.dto.TaskView;
import com.implmind.server.document.dto.UploadResponse;
import com.implmind.server.document.entity.Document;
import com.implmind.server.document.entity.IngestTask;
import com.implmind.server.document.mapper.ChunkMapper;
import com.implmind.server.document.mapper.ChunkRow;
import com.implmind.server.document.mapper.DocumentMapper;
import com.implmind.server.document.mapper.IngestTaskMapper;
import com.implmind.server.kb.service.KbAccessService;
import com.implmind.server.security.AuthUser;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** 文档（ARCHITECTURE.md 5.3、5.7、7.1，规则见 docs/adr/0012-documents-and-ingest-dispatch.md）。 */
@Service
public class DocumentService {

  private static final Logger log = LoggerFactory.getLogger(DocumentService.class);

  private final DocumentMapper documents;
  private final ChunkMapper chunks;
  private final IngestTaskMapper tasks;
  private final KbAccessService access;
  private final UploadStorage storage;
  private final IngestPublisher publisher;
  private final TransactionTemplate tx;

  public DocumentService(
      DocumentMapper documents,
      ChunkMapper chunks,
      IngestTaskMapper tasks,
      KbAccessService access,
      UploadStorage storage,
      IngestPublisher publisher,
      PlatformTransactionManager txManager) {
    this.documents = documents;
    this.chunks = chunks;
    this.tasks = tasks;
    this.access = access;
    this.storage = storage;
    this.publisher = publisher;
    this.tx = new TransactionTemplate(txManager);
  }

  public UploadResponse upload(AuthUser user, long kbId, String originalName, InputStream in) {
    access.requireManager(user, kbId);
    UploadStorage.Inspected file;
    try {
      file = storage.inspect(originalName, in, kbId);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    String storagePath = null;
    boolean committed = false;
    try {
      if (documents.findDuplicate(kbId, file.sha256()) != null) {
        throw new BusinessException(ErrorCode.FILE_DUPLICATED);
      }
      storagePath = storage.promote(file, kbId);
      String path = storagePath;
      Document doc = new Document();
      doc.setKbId(kbId);
      doc.setFileName(file.fileName());
      doc.setFileType(file.type());
      doc.setFileSize(file.size());
      doc.setFileHash(file.sha256());
      doc.setStoragePath(path);
      doc.setUploadedBy(user.id());
      IngestTask task = new IngestTask();
      task.setKbId(kbId);
      task.setAction("index");
      tx.executeWithoutResult(status -> {
        try {
          documents.insert(doc);
        } catch (DuplicateKeyException e) {
          // 两个人同时上传同一个文件：先查再插挡不住，由唯一索引裁决
          throw new BusinessException(ErrorCode.FILE_DUPLICATED);
        }
        task.setDocId(doc.getId());
        tasks.insert(task);
      });
      committed = true;
      publisher.publish(task.getId());
      log.info("上传文档 docId={} kbId={} type={}", doc.getId(), kbId, file.type());
      return new UploadResponse(
          DocumentView.of(documents.selectById(doc.getId())),
          TaskView.of(tasks.selectById(task.getId())));
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    } finally {
      storage.deleteTemp(file);
      if (!committed && storagePath != null) {
        storage.delete(storagePath); // 事务失败：不留孤儿文件
      }
    }
  }

  public PageResponse<DocumentView> list(AuthUser user, long kbId, int page, int size) {
    access.requireMember(user, kbId);
    Page<Document> result =
        documents.selectPage(
            new Page<>(page, size),
            new LambdaQueryWrapper<Document>()
                .eq(Document::getKbId, kbId)
                .orderByDesc(Document::getId));
    return PageResponse.of(result, DocumentView::of);
  }

  public DocumentView get(AuthUser user, long id) {
    return DocumentView.of(loadAuthorized(user, id, false));
  }

  public PageResponse<ChunkView> chunks(AuthUser user, long id, int page, int size) {
    loadAuthorized(user, id, true);
    Page<ChunkRow> result = new Page<>(page, size);
    chunks.pageByDoc(result, id);
    return PageResponse.of(result, ChunkView::of);
  }

  public DocumentView reindex(AuthUser user, long id) {
    Document doc = loadAuthorized(user, id, true);
    IngestTask task = new IngestTask();
    task.setKbId(doc.getKbId()); // 权限检查已经取到了文档，不要再按 id 查一次：两次之间文档可能被删
    task.setDocId(id);
    task.setAction("reindex");
    tx.executeWithoutResult(status -> {
      if (documents.markPendingForReindex(id) == 0) {
        throw busyOrGone(id);
      }
      tasks.insert(task);
    });
    // 先读后投递：Worker 可能在毫秒内认领任务并改掉状态，投递之后再读，响应里的状态就不确定了
    Document committed = documents.selectById(id);
    publisher.publish(task.getId());
    log.info("重新入库 docId={}", id);
    if (committed == null) {
      // 事务提交之后、读取之前，文档刚好被别人删除。任务已经投递，Worker 会发现"文档已被删除"并跳过
      throw new BusinessException(ErrorCode.DOCUMENT_NOT_FOUND);
    }
    return DocumentView.of(committed);
  }

  public void delete(AuthUser user, long id) {
    Document doc = loadAuthorized(user, id, true);
    IngestTask task = new IngestTask();
    task.setKbId(doc.getKbId());
    task.setDocId(id);
    task.setAction("delete_doc");
    tx.executeWithoutResult(status -> {
      if (documents.softDelete(id) == 0) {
        throw busyOrGone(id);
      }
      tasks.insert(task);
    });
    publisher.publish(task.getId());
    storage.delete(doc.getStoragePath());
    log.info("删除文档 docId={}", id);
  }

  // ------------------------------------------------------------------ 访问判断

  /** 按文档 id 取文档并判断权限。MEMBER 对"不存在的文档"和"所在库无权访问"得到同样的 40301，不暴露 id； ADMIN 对不存在的得到 40401。 */
  private Document loadAuthorized(AuthUser user, long id, boolean manage) {
    Document doc = documents.selectById(id);
    if (doc == null) {
      throw new BusinessException(
          user.isAdmin() ? ErrorCode.DOCUMENT_NOT_FOUND : ErrorCode.KB_ACCESS_DENIED);
    }
    if (manage) {
      access.requireManager(user, doc.getKbId());
    } else {
      access.requireMember(user, doc.getKbId());
    }
    return doc;
  }

  /** 条件更新没有命中：文档还在就是状态不对（40902），否则是刚好被别人删了（40401）。 */
  private BusinessException busyOrGone(long id) {
    return new BusinessException(
        documents.selectById(id) == null ? ErrorCode.DOCUMENT_NOT_FOUND : ErrorCode.DOCUMENT_BUSY);
  }
}
