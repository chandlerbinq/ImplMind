package com.implmind.server.document.dto;

/** 上传的响应：文档，以及为它创建的入库任务（ARCHITECTURE.md 5.3）。 */
public record UploadResponse(DocumentView document, TaskView task) {}
