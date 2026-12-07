package com.implmind.server.common.exception;

/**
 * 业务错误码，与 ARCHITECTURE.md 5.2 一致。
 *
 * <p>HTTP 状态码取错误码前三位（40301 → 403）。新增错误码必须先改文档。
 */
public enum ErrorCode {
  OK(0, "ok"),

  VALIDATION_FAILED(40001, "参数校验失败"),

  UNAUTHORIZED(40101, "未登录"),
  TOKEN_EXPIRED(40102, "登录已过期"),
  BAD_CREDENTIALS(40103, "账号或密码错误"),

  KB_ACCESS_DENIED(40301, "无权访问该知识库"),

  NOT_FOUND(40400, "资源不存在"),
  DOCUMENT_NOT_FOUND(40401, "文档不存在"),

  FILE_DUPLICATED(40901, "文件已存在"),
  DOCUMENT_BUSY(40902, "文档正在处理中，不能重新入库或删除"),

  FILE_TOO_LARGE(41300, "文件过大"),
  UNSUPPORTED_FILE_TYPE(41500, "文件类型不支持"),

  TOO_MANY_REQUESTS(42900, "请求过于频繁"),

  INTERNAL_ERROR(50000, "服务内部错误"),
  AI_UNAVAILABLE(50001, "AI 服务不可用"),
  MODEL_CALL_FAILED(50002, "模型调用失败");

  private final int code;
  private final String message;

  ErrorCode(int code, String message) {
    this.code = code;
    this.message = message;
  }

  public int code() {
    return code;
  }

  public String message() {
    return message;
  }

  public int httpStatus() {
    return code == 0 ? 200 : code / 100;
  }
}
