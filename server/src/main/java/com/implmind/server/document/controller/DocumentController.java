package com.implmind.server.document.controller;

import com.implmind.server.common.response.ApiResponse;
import com.implmind.server.common.response.PageResponse;
import com.implmind.server.document.dto.ChunkView;
import com.implmind.server.document.dto.DocumentView;
import com.implmind.server.document.dto.UploadResponse;
import com.implmind.server.document.service.DocumentService;
import com.implmind.server.security.AuthUser;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import java.io.IOException;
import java.io.UncheckedIOException;
import org.springframework.http.MediaType;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

/** 文档。权限按文档所在的知识库判断，在 DocumentService 里。 */
@RestController
@RequestMapping("/api/v1")
@Validated
public class DocumentController {

  private final DocumentService documents;

  public DocumentController(DocumentService documents) {
    this.documents = documents;
  }

  @PostMapping(path = "/kbs/{kbId}/documents", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
  public ApiResponse<UploadResponse> upload(
      @AuthenticationPrincipal AuthUser user,
      @PathVariable long kbId,
      @RequestParam("file") MultipartFile file) {
    try (var in = file.getInputStream()) {
      return ApiResponse.ok(documents.upload(user, kbId, file.getOriginalFilename(), in));
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  @GetMapping("/kbs/{kbId}/documents")
  public ApiResponse<PageResponse<DocumentView>> list(
      @AuthenticationPrincipal AuthUser user,
      @PathVariable long kbId,
      @RequestParam(defaultValue = "1") @Min(1) int page,
      @RequestParam(defaultValue = "20") @Min(1) @Max(100) int size) {
    return ApiResponse.ok(documents.list(user, kbId, page, size));
  }

  @GetMapping("/documents/{id}")
  public ApiResponse<DocumentView> get(
      @AuthenticationPrincipal AuthUser user, @PathVariable long id) {
    return ApiResponse.ok(documents.get(user, id));
  }

  @GetMapping("/documents/{id}/chunks")
  public ApiResponse<PageResponse<ChunkView>> chunks(
      @AuthenticationPrincipal AuthUser user,
      @PathVariable long id,
      @RequestParam(defaultValue = "1") @Min(1) int page,
      @RequestParam(defaultValue = "20") @Min(1) @Max(100) int size) {
    return ApiResponse.ok(documents.chunks(user, id, page, size));
  }

  @PostMapping("/documents/{id}/reindex")
  public ApiResponse<DocumentView> reindex(
      @AuthenticationPrincipal AuthUser user, @PathVariable long id) {
    return ApiResponse.ok(documents.reindex(user, id));
  }

  @DeleteMapping("/documents/{id}")
  public ApiResponse<Void> delete(@AuthenticationPrincipal AuthUser user, @PathVariable long id) {
    documents.delete(user, id);
    return ApiResponse.ok();
  }
}
