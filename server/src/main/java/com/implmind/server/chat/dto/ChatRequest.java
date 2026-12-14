package com.implmind.server.chat.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * 提问。字符数的精确检查（最多 2000 个 Unicode 字符、不含 NUL 等）在服务里做；这里的 {@code @Size} 只是挡住过大的请求体： 2000 个字符最多占 4000 个
 * UTF-16 单元。
 */
public record ChatRequest(@NotBlank @Size(max = 4000) String query) {}
