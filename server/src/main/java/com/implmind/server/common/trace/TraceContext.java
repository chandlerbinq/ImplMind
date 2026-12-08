package com.implmind.server.common.trace;

import org.slf4j.MDC;

/** 链路追踪标识：每个请求一个 traceId，写入 MDC（日志）、响应头和响应体，并透传给 Python 服务。 */
public final class TraceContext {

  /** HTTP 头与 Java→Python 内部调用共用同一个名字（ARCHITECTURE.md 5.4）。 */
  public static final String HEADER = "X-Trace-Id";

  public static final String MDC_KEY = "traceId";

  private TraceContext() {}

  /** 当前请求的 traceId；不在请求线程中时返回 null。 */
  public static String current() {
    return MDC.get(MDC_KEY);
  }
}
