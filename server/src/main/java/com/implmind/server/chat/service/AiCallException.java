package com.implmind.server.chat.service;

/** 调用 Python AI 服务失败。消息是固定文案，不带请求内容、响应内容和底层异常的细节：这些会被写进日志，也可能被转发给前端。 */
public final class AiCallException extends Exception {

  /** 失败的种类，对应发给前端的错误：UNAVAILABLE → 50001，TIMEOUT → 50002。 */
  public enum Kind {
    UNAVAILABLE,
    TIMEOUT
  }

  private final Kind kind;

  public AiCallException(Kind kind) {
    super(kind == Kind.TIMEOUT ? "AI 服务响应超时" : "AI 服务不可用");
    this.kind = kind;
  }

  public Kind kind() {
    return kind;
  }
}
