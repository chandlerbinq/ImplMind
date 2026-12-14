package com.implmind.server;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import tools.jackson.databind.json.JsonMapper;

/**
 * 测试里充当 Python AI 服务的桩：JDK 自带的 HTTP 服务器，可以精确控制每个事件的发送时机（卡住不发、发一半就断、发完不关），
 * 用来测超时、断流和客户端中途断开。记录收到的每个请求，用来核对 Java 发出的头和请求体。
 */
public final class StubAiServer implements AutoCloseable {

  private static final JsonMapper JSON = JsonMapper.builder().build();

  /** 桩收到的一个请求。{@code headers} 的名字统一为小写。 */
  public record Received(String method, String path, Map<String, String> headers, String body) {}

  @FunctionalInterface
  public interface Handler {
    void handle(Call call) throws Exception;
  }

  /** 一次请求的上下文，提供发送响应的各种方式。 */
  public final class Call {
    private final HttpExchange exchange;
    private final Received request;
    private OutputStream out;

    private Call(HttpExchange exchange, Received request) {
      this.exchange = exchange;
      this.request = request;
    }

    public Received request() {
      return request;
    }

    /** 一次性返回完整的响应（用于 4xx、5xx、重定向等）。 */
    public void respond(int status, String contentType, String body) throws IOException {
      byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
      exchange.getResponseHeaders().set("Content-Type", contentType);
      exchange.sendResponseHeaders(status, bytes.length);
      try (OutputStream stream = exchange.getResponseBody()) {
        stream.write(bytes);
      }
    }

    public void redirect(String location) throws IOException {
      exchange.getResponseHeaders().set("Location", location);
      exchange.sendResponseHeaders(302, -1);
      exchange.close();
    }

    /** 发送响应头：200、{@code text/event-stream}、分块传输。之后用 {@link #send} 一段一段发。 */
    public void startEventStream() throws IOException {
      // Starlette 给 text/* 的响应都会加上 charset
      startEventStream("text/event-stream; charset=utf-8");
    }

    public void startEventStream(String contentType) throws IOException {
      exchange.getResponseHeaders().set("Content-Type", contentType);
      exchange.getResponseHeaders().set("Cache-Control", "no-cache");
      exchange.sendResponseHeaders(200, 0);
      out = exchange.getResponseBody();
    }

    /**
     * 与 {@link #startEventStream()} 相同，但声明了一个比实际发送的更大的 Content-Length：之后 {@link #dropConnection()}
     * 就是一次真正的"连接中途断了"。（分块传输时关闭连接会补上结束块，客户端看到的是正常结束。）
     */
    public void startEventStreamThatWillBeCut() throws IOException {
      exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
      exchange.sendResponseHeaders(200, 1_000_000);
      out = exchange.getResponseBody();
    }

    /** 写出并立刻 flush。客户端已经断开时抛出 IOException，同时记下"被中止了一次"。 */
    public void send(String raw) throws IOException {
      try {
        out.write(raw.getBytes(StandardCharsets.UTF_8));
        out.flush();
      } catch (IOException e) {
        markAborted();
        throw e;
      }
    }

    public void sendAll(String... events) throws IOException {
      for (String event : events) {
        send(event);
      }
    }

    /** 正常结束响应。 */
    public void finish() throws IOException {
      out.close();
    }

    /** 不发完就关掉连接，模拟 Python 进程在中途挂掉；要先用 {@link #startEventStreamThatWillBeCut()} 开始响应。 */
    public void dropConnection() {
      exchange.close();
    }

    /** 每隔 {@code intervalMillis} 发一条注释，直到客户端断开；用来模拟"一直在产出但不结束"和"卡住等客户端断开"。 */
    public void pingUntilClosed(long intervalMillis) throws InterruptedException {
      try {
        while (true) {
          send(": ping\n\n");
          Thread.sleep(intervalMillis);
        }
      } catch (IOException e) {
        // 客户端断开了，send 已经记录
      }
    }

    private void markAborted() {
      aborted.incrementAndGet();
      abortedSignal.countDown();
    }
  }

  private final HttpServer server;
  private final List<Received> received = new CopyOnWriteArrayList<>();
  private final AtomicInteger aborted = new AtomicInteger();
  private volatile CountDownLatch abortedSignal = new CountDownLatch(1);
  private volatile Handler handler = StubAiServer::noHandler;

  private StubAiServer(HttpServer server) {
    this.server = server;
  }

  public static StubAiServer start() {
    try {
      HttpServer server =
          HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
      StubAiServer stub = new StubAiServer(server);
      server.createContext("/", stub::dispatch);
      server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
      server.start();
      return stub;
    } catch (IOException e) {
      throw new IllegalStateException("启动 AI 桩服务失败", e);
    }
  }

  public String url() {
    return "http://127.0.0.1:" + server.getAddress().getPort();
  }

  /** 设置之后所有请求的处理方式。 */
  public void handle(Handler handler) {
    this.handler = handler;
  }

  public List<Received> requests() {
    return List.copyOf(received);
  }

  /** 客户端中途断开（桩写入失败）的次数。 */
  public int abortedCount() {
    return aborted.get();
  }

  /** 等到桩发现客户端断开，最多等 {@code millis}。 */
  public boolean awaitAborted(long millis) throws InterruptedException {
    return abortedSignal.await(millis, TimeUnit.MILLISECONDS);
  }

  /** 清除记录，处理方式恢复为"没有设置"（返回 500）。每个测试开始前调用。 */
  public void reset() {
    received.clear();
    aborted.set(0);
    abortedSignal = new CountDownLatch(1);
    handler = StubAiServer::noHandler;
  }

  @Override
  public void close() {
    server.stop(0);
  }

  private void dispatch(HttpExchange exchange) throws IOException {
    Map<String, String> headers =
        exchange.getRequestHeaders().entrySet().stream()
            .collect(
                Collectors.toMap(
                    e -> e.getKey().toLowerCase(Locale.ROOT),
                    e -> String.join(",", e.getValue()),
                    (a, b) -> a));
    String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
    Received request =
        new Received(
            exchange.getRequestMethod(), exchange.getRequestURI().getPath(), headers, body);
    received.add(request);
    Call call = new Call(exchange, request);
    try {
      handler.handle(call);
    } catch (IOException e) {
      // 客户端先断开：写入失败已经记录，没有别的要做
    } catch (Exception e) {
      exchange.close();
    }
  }

  private static void noHandler(Call call) throws IOException {
    call.respond(500, "text/plain", "桩服务没有设置处理方式");
  }

  // ------------------------------------------------------------------ 事件构造

  public static String token(String text) {
    return event("token", Map.of("text", text));
  }

  public static String citations(List<Map<String, Object>> items) {
    return event("citations", Map.of("items", items));
  }

  /** 引用里的一项，字段与 ARCHITECTURE.md 5.5 一致。 */
  public static Map<String, Object> citation(int index, String docName, String content) {
    return Map.of(
        "index",
        index,
        "chunkId",
        "1" + index,
        "docId",
        "2" + index,
        "docName",
        docName,
        "pageNo",
        3,
        "headingPath",
        "手册 > 安装",
        "content",
        content);
  }

  public static String done(Integer promptTokens, Integer completionTokens, long latencyMs) {
    Map<String, Object> usage = new java.util.LinkedHashMap<>();
    usage.put("promptTokens", promptTokens);
    usage.put("completionTokens", completionTokens);
    Map<String, Object> data = new java.util.LinkedHashMap<>();
    data.put("messageId", null);
    data.put("usage", usage);
    data.put("latencyMs", latencyMs);
    return event("done", data);
  }

  public static String error(int code, String message) {
    return event("error", Map.of("code", code, "message", message));
  }

  public static String event(String name, Object data) {
    return "event: " + name + "\ndata: " + JSON.writeValueAsString(data) + "\n\n";
  }
}
