package com.implmind.server.document.controller;

import com.implmind.server.common.response.ApiResponse;
import com.implmind.server.common.response.PageResponse;
import com.implmind.server.document.dto.ChunkView;
import com.implmind.server.document.dto.DocumentView;
import com.implmind.server.document.dto.UploadResponse;
import com.implmind.server.document.service.DocumentService;
import com.implmind.server.security.AuthUser;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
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
@Tag(
    name = "文档",
    description = "上传、查看、重新入库、删除。入库是异步的：上传后文档为 `PENDING`，依次变为 `PROCESSING`、`READY` 或 `FAILED`。")
@RestController
@RequestMapping("/api/v1")
@Validated
public class DocumentController {

  private final DocumentService documents;

  public DocumentController(DocumentService documents) {
    this.documents = documents;
  }

  @Operation(
      summary = "上传文档（该库 MANAGER）",
      description =
          "multipart，字段名 `file`。支持 pdf、docx、md；扩展名和内容都要符合，否则 41500；太大 41300；同库内容重复 40901。")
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

  @Operation(summary = "文档列表（分页，新的在前）", description = "该库成员可看。含 `status`、`chunkCount`、`errorMsg`。")
  @GetMapping("/kbs/{kbId}/documents")
  public ApiResponse<PageResponse<DocumentView>> list(
      @AuthenticationPrincipal AuthUser user,
      @PathVariable long kbId,
      @RequestParam(defaultValue = "1") @Min(1) int page,
      @RequestParam(defaultValue = "20") @Min(1) @Max(100) int size) {
    return ApiResponse.ok(documents.list(user, kbId, page, size));
  }

  @Operation(summary = "文档详情", description = "普通成员访问不存在的文档得到 40301，管理员得到 40401。")
  @GetMapping("/documents/{id}")
  public ApiResponse<DocumentView> get(
      @AuthenticationPrincipal AuthUser user, @PathVariable long id) {
    return ApiResponse.ok(documents.get(user, id));
  }

  @Operation(summary = "切片列表（该库 MANAGER，调试用）", description = "按 `chunk_index` 排序，不含向量。")
  @GetMapping("/documents/{id}/chunks")
  public ApiResponse<PageResponse<ChunkView>> chunks(
      @AuthenticationPrincipal AuthUser user,
      @PathVariable long id,
      @RequestParam(defaultValue = "1") @Min(1) int page,
      @RequestParam(defaultValue = "20") @Min(1) @Max(100) int size) {
    return ApiResponse.ok(documents.chunks(user, id, page, size));
  }

  @Operation(summary = "重新入库（该库 MANAGER）", description = "只有 `READY`、`FAILED` 的文档可以，否则 40902。")
  @PostMapping("/documents/{id}/reindex")
  public ApiResponse<DocumentView> reindex(
      @AuthenticationPrincipal AuthUser user, @PathVariable long id) {
    return ApiResponse.ok(documents.reindex(user, id));
  }

  @Operation(
      summary = "删除文档（该库 MANAGER）",
      description = "只有 `READY`、`FAILED` 的文档可以，否则 40902。软删除，异步删除切片，并删除磁盘上的文件。")
  @DeleteMapping("/documents/{id}")
  public ApiResponse<Void> delete(@AuthenticationPrincipal AuthUser user, @PathVariable long id) {
    documents.delete(user, id);
    return ApiResponse.ok();
  }
}
