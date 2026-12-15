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

  /** 已登录但角色不够（如 MEMBER 访问 ADMIN 接口）。无权访问某个知识库用 40301。 */
  FORBIDDEN(40300, "无权限"),
  KB_ACCESS_DENIED(40301, "无权访问该知识库"),

  NOT_FOUND(40400, "资源不存在"),
  DOCUMENT_NOT_FOUND(40401, "文档不存在"),
  /** 只有 ADMIN 会得到它；MEMBER 访问不存在的知识库得到 40301，不暴露哪些 id 存在。 */
  KB_NOT_FOUND(40402, "知识库不存在"),
  METHOD_NOT_ALLOWED(40500, "请求方法不支持"),
  NOT_ACCEPTABLE(40600, "不支持请求的响应类型"),

  FILE_DUPLICATED(40901, "文件已存在"),
  DOCUMENT_BUSY(40902, "文档正在处理中，不能重新入库或删除"),
  USERNAME_TAKEN(40903, "用户名已存在"),
  LAST_ADMIN(40904, "不能让系统没有可用的管理员"),
  CONVERSATION_BUSY(40905, "该会话正在生成回答，请稍后再试"),

  FILE_TOO_LARGE(41300, "文件过大"),
  /** 业务校验：上传文件的类型不在支持范围内。 */
  UNSUPPORTED_FILE_TYPE(41500, "文件类型不支持"),
  /** 框架层：请求的 Content-Type 与接口要求不符。与 41500 区分，前端对两者的处理完全不同。 */
  UNSUPPORTED_MEDIA_TYPE(41501, "请求内容类型不支持"),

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
