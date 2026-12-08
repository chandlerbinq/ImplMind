package com.implmind.server.common.response;

import com.implmind.server.common.exception.ErrorCode;
import com.implmind.server.common.trace.TraceContext;

/** 统一响应：{@code {code, message, data, traceId}}（ARCHITECTURE.md 5.1）。 */
public record ApiResponse<T>(int code, String message, T data, String traceId) {

  public static <T> ApiResponse<T> ok(T data) {
    return new ApiResponse<>(
        ErrorCode.OK.code(), ErrorCode.OK.message(), data, TraceContext.current());
  }

  public static ApiResponse<Void> ok() {
    return ok(null);
  }

  public static ApiResponse<Void> error(ErrorCode errorCode, String message) {
    return error(errorCode.code(), message);
  }

  public static ApiResponse<Void> error(int code, String message) {
    return new ApiResponse<>(code, message, null, TraceContext.current());
  }
}
