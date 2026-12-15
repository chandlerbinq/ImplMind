package com.implmind.server.chat.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.implmind.server.chat.entity.Conversation;
import com.implmind.server.chat.entity.Message;
import com.implmind.server.chat.mapper.ConversationMapper;
import com.implmind.server.chat.mapper.MessageMapper;
import com.implmind.server.chat.service.SseEventReader.Event;
import com.implmind.server.common.exception.BusinessException;
import com.implmind.server.common.exception.ErrorCode;
import com.implmind.server.common.text.TextChecks;
import com.implmind.server.common.trace.TraceContext;
import com.implmind.server.kb.KbRole;
import com.implmind.server.kb.service.KbAccessService;
import com.implmind.server.security.AuthUser;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 提问：预检、保存提问、转发 Python 的 SSE、保存回答（ARCHITECTURE.md 7.3，决定见 docs/adr/0013）。
 *
 * <p>分两步，对应 HTTP 响应头提交前后：{@link #prepare} 里的失败抛 {@link BusinessException}，由全局异常处理返回 JSON 错误；{@link
 * #stream} 开始之后的所有失败都以 SSE 的 {@code error} 事件返回，不再抛出异常（响应头已提交，抛出来也改不了响应）。
 *
 * <p>日志里不记提问、回答和引用的内容，只记长度、条数、耗时和状态。
 */
@Service
public class ChatService {

  private static final Logger log = LoggerFactory.getLogger(ChatService.class);

  /** 与 Python 的 {@code MAX_QUERY_LENGTH} 一致。 */
  static final int MAX_QUERY_CHARS = 2000;

  private static final int MAX_ERROR_MESSAGE_CHARS = 200;

  private final ConversationService conversations;
  private final KbAccessService access;
  private final ChatRateLimiter limiter;
  private final ChatLock lock;
  private final MessageMapper messages;
  private final ConversationMapper conversationMapper;
  private final AiChatClient ai;
  private final JsonMapper json;
  private final TransactionTemplate tx;

  public ChatService(
      ConversationService conversations,
      KbAccessService access,
      ChatRateLimiter limiter,
      ChatLock lock,
      MessageMapper messages,
      ConversationMapper conversationMapper,
      AiChatClient ai,
      JsonMapper json,
      PlatformTransactionManager txManager) {
    this.conversations = conversations;
    this.access = access;
    this.limiter = limiter;
    this.lock = lock;
    this.messages = messages;
    this.conversationMapper = conversationMapper;
    this.ai = ai;
    this.json = json;
    this.tx = new TransactionTemplate(txManager);
  }

  // ------------------------------------------------------------------ 预检

  /**
   * 预检并保存提问（ADR 0013 的顺序）。成功时返回的会话持有并发锁，调用方必须关闭它。
   *
   * @throws BusinessException 40001 提问不合法，40400 会话不存在或不是自己的，40301 没有可检索的知识库，42900 超过限流，40905 会话正在回答
   */
  public ChatSession prepare(AuthUser user, long conversationId, String rawQuery) {
    String query = rawQuery == null ? "" : rawQuery.strip();
    if (query.isEmpty()
        || query.codePointCount(0, query.length()) > MAX_QUERY_CHARS
        || TextChecks.hasIllegalChars(query)) {
      throw new BusinessException(
          ErrorCode.VALIDATION_FAILED, "query 不能为空，最多 2000 个字符，且不能含有 NUL 等非法字符");
    }
    Conversation conversation = conversations.requireOwned(user, conversationId);

    // 会话创建时的知识库 ∩ 现在还能访问的（权限被收回、被删除的库自动排除）
    Map<Long, KbRole> accessible = access.accessible(user);
    List<Long> kbIds = conversation.getKbIds().stream().filter(accessible::containsKey).toList();
    if (kbIds.isEmpty()) {
      throw new BusinessException(ErrorCode.KB_ACCESS_DENIED);
    }

    if (!limiter.tryAcquire(user.id())) {
      throw new BusinessException(ErrorCode.TOO_MANY_REQUESTS);
    }
    ChatLock.Lease lease =
        lock.tryAcquire(conversationId)
            .orElseThrow(() -> new BusinessException(ErrorCode.CONVERSATION_BUSY));
    try {
      // 先取历史再保存本次提问：历史不含本次提问
      List<HistoryItem> history = history(conversationId);
      saveQuestion(conversationId, query);
      return new ChatSession(conversationId, query, kbIds, history, TraceContext.current(), lease);
    } catch (RuntimeException e) {
      lease.close();
      throw e;
    }
  }

  private List<HistoryItem> history(long conversationId) {
    Page<Message> recent =
        messages.selectPage(
            new Page<>(1, ChatHistory.FETCH_LIMIT, false),
            new LambdaQueryWrapper<Message>()
                // 历史只用这几列；不读 citations，它们体积大
                .select(Message::getId, Message::getRole, Message::getContent, Message::getStatus)
                .eq(Message::getConversationId, conversationId)
                .orderByDesc(Message::getId));
    List<Message> ascending = new ArrayList<>(recent.getRecords());
    Collections.reverse(ascending);
    return ChatHistory.select(ascending);
  }

  /** 保存提问、必要时设置标题、更新会话的最近活动时间，同一个事务。 */
  private void saveQuestion(long conversationId, String query) {
    tx.executeWithoutResult(status -> {
      Message question = new Message();
      question.setConversationId(conversationId);
      question.setRole(Message.ROLE_USER);
      question.setContent(query);
      question.setStatus(Message.STATUS_OK);
      messages.insert(question);
      String title = ChatText.singleLine(query, ChatText.AUTO_TITLE_CHARS);
      if (title != null) {
        conversationMapper.setTitleIfAbsent(conversationId, title);
      }
      conversationMapper.touch(conversationId);
    });
  }

  // ------------------------------------------------------------------ 转发

  /**
   * 提交响应头并转发 Python 的回答，直到 {@code done}、{@code error}、失败或前端断开。不会抛出异常。
   *
   * <p>结束时一定保存了一条助手消息（成功是 OK，其余是 ERROR，内容是已经收到的部分文本），除非保存本身失败。
   */
  public void stream(ChatSession session, SseSink sink) {
    Run run = new Run(session, sink);
    try {
      run.execute();
    } catch (ClientGone e) {
      run.saveFailureQuietly();
      log.info("前端中途断开，已关闭到 AI 服务的连接 conversationId={}", session.conversationId);
    } catch (RuntimeException e) {
      log.error("问答转发出现未预期的异常 conversationId={}", session.conversationId, e);
      run.saveFailureQuietly();
      run.failQuietly(Failure.INTERNAL);
    }
  }

  /** 前端已经断开（写入失败）。没有堆栈：它是流程控制，不是错误。 */
  private static final class ClientGone extends RuntimeException {
    ClientGone() {
      super("前端已断开", null, false, false);
    }
  }

  /** 发给前端的失败，以及保存失败的回答时对应的错误。 */
  private record Failure(int code, String message) {

    static final Failure UNAVAILABLE =
        new Failure(ErrorCode.AI_UNAVAILABLE.code(), ErrorCode.AI_UNAVAILABLE.message());
    static final Failure TIMEOUT = new Failure(ErrorCode.MODEL_CALL_FAILED.code(), "模型响应超时");
    static final Failure INTERNAL =
        new Failure(ErrorCode.INTERNAL_ERROR.code(), ErrorCode.INTERNAL_ERROR.message());

    static Failure of(AiCallException e) {
      return e.kind() == AiCallException.Kind.TIMEOUT ? TIMEOUT : UNAVAILABLE;
    }
  }

  /** 一次转发的过程状态。 */
  private final class Run {

    private final ChatSession session;
    private final SseSink sink;
    private final long startedAt = System.nanoTime();
    private final StringBuilder answer = new StringBuilder();
    private JsonNode citations;
    private boolean saved;

    Run(ChatSession session, SseSink sink) {
      this.session = session;
      this.sink = sink;
    }

    void execute() {
      try {
        sink.start();
      } catch (IOException e) {
        throw new ClientGone();
      }
      String requestJson =
          json.writeValueAsString(new AiChatRequest(session.query, session.kbIds, session.history));
      AiStream upstream;
      try {
        upstream = ai.open(requestJson, session.traceId);
      } catch (AiCallException e) {
        fail(Failure.of(e));
        return;
      }
      try (upstream) {
        while (true) {
          Event event;
          try {
            event = upstream.next();
          } catch (AiCallException e) {
            fail(Failure.of(e));
            return;
          }
          if (event == null) {
            // 流在 done 或 error 之前结束
            fail(Failure.UNAVAILABLE);
            return;
          }
          if (!handle(event)) {
            return;
          }
        }
      }
    }

    /** 处理一个上游事件。返回 false 表示已经结束（收到终结事件，或出了问题）。 */
    private boolean handle(Event event) {
      try {
        return switch (event.name()) {
          case "token" -> onToken(json.readTree(event.data()));
          case "citations" -> onCitations(json.readTree(event.data()));
          case "done" -> {
            onDone(json.readTree(event.data()));
            yield false;
          }
          case "error" -> {
            onUpstreamError(json.readTree(event.data()));
            yield false;
          }
          default -> true; // 未知事件：忽略，也不解析
        };
      } catch (JacksonException e) {
        log.warn("AI 服务发来的事件不是合法的 JSON：event={}", event.name());
        fail(Failure.UNAVAILABLE);
        return false;
      }
    }

    private boolean onToken(JsonNode data) {
      JsonNode text = data.path("text");
      if (!text.isString()) {
        return violation("token");
      }
      // 先发送、后累加：保存下来的是前端实际收到的内容（发送失败说明前端已经断开）
      emit("token", Map.of("text", text.asString()));
      answer.append(text.asString());
      return true;
    }

    private boolean onCitations(JsonNode data) {
      JsonNode items = data.path("items");
      if (!items.isArray()) {
        return violation("citations");
      }
      citations = items;
      emit("citations", Map.of("items", items));
      return true;
    }

    private void onDone(JsonNode data) {
      if (!data.isObject()) {
        violation("done");
        return;
      }
      JsonNode usage = data.path("usage");
      Integer promptTokens = nonNegativeInt(usage.path("promptTokens"));
      Integer completionTokens = nonNegativeInt(usage.path("completionTokens"));
      Integer latencyMs = nonNegativeInt(data.path("latencyMs"));
      if (latencyMs == null) {
        latencyMs = (int) Math.min(Integer.MAX_VALUE, elapsedMillis());
      }
      long messageId;
      try {
        // 先保存、后发送：done 里的 messageId 一定是已经存在的消息
        messageId =
            saveAssistant(Message.STATUS_OK, citations, promptTokens, completionTokens, latencyMs);
      } catch (RuntimeException e) {
        log.error("保存回答失败 conversationId={}", session.conversationId, e);
        // 尽量留一条 ERROR 的消息（不带引用，避开可能就是引用里的内容导致的失败），再告诉前端
        fail(Failure.INTERNAL);
        return;
      }
      Map<String, Object> usageOut = new LinkedHashMap<>();
      usageOut.put("promptTokens", promptTokens);
      usageOut.put("completionTokens", completionTokens);
      Map<String, Object> out = new LinkedHashMap<>();
      out.put("messageId", Long.toString(messageId));
      out.put("usage", usageOut);
      out.put("latencyMs", latencyMs);
      log.info(
          "问答完成 conversationId={} answerChars={} citations={} latencyMs={}",
          session.conversationId,
          answer.length(),
          citations == null ? 0 : citations.size(),
          latencyMs);
      emit("done", out);
    }

    private void onUpstreamError(JsonNode data) {
      JsonNode code = data.path("code");
      JsonNode message = data.path("message");
      boolean wellFormed =
          code.isIntegralNumber()
              && code.canConvertToInt()
              && code.asInt() >= 50000
              && code.asInt() <= 50099
              && message.isString()
              && !message.asString().isBlank()
              && message.asString().length() <= MAX_ERROR_MESSAGE_CHARS;
      if (!wellFormed) {
        violation("error");
        return;
      }
      fail(new Failure(code.asInt(), message.asString()));
    }

    /** 上游事件的格式不对：当作 AI 服务不可用。 */
    private boolean violation(String event) {
      log.warn("AI 服务发来的 {} 事件格式不对 conversationId={}", event, session.conversationId);
      fail(Failure.UNAVAILABLE);
      return false;
    }

    /** 保存失败的回答，再把错误发给前端。 */
    private void fail(Failure failure) {
      saveFailureQuietly();
      log.warn(
          "问答失败 conversationId={} code={} answerChars={}",
          session.conversationId,
          failure.code(),
          answer.length());
      emit("error", Map.of("code", failure.code(), "message", failure.message()));
    }

    /** 只告诉前端，不保存。前端也断开了就算了。 */
    void failQuietly(Failure failure) {
      try {
        emit("error", Map.of("code", failure.code(), "message", failure.message()));
      } catch (ClientGone e) {
        // 没有人可以通知了
      }
    }

    /** 保存一条 ERROR 的助手消息（已收到的部分文本）。已经保存过了就什么都不做。 */
    void saveFailureQuietly() {
      if (saved) {
        return;
      }
      try {
        saveAssistant(Message.STATUS_ERROR, null, null, null, null);
      } catch (RuntimeException e) {
        log.error("保存失败的回答时出错 conversationId={}", session.conversationId, e);
      }
    }

    private long saveAssistant(
        String status,
        JsonNode citationItems,
        Integer promptTokens,
        Integer completionTokens,
        Integer latencyMs) {
      Message message = new Message();
      message.setConversationId(session.conversationId);
      message.setRole(Message.ROLE_ASSISTANT);
      message.setContent(TextChecks.stripNul(answer.toString()));
      message.setStatus(status);
      message.setCitations(citationItems);
      message.setPromptTokens(promptTokens);
      message.setCompletionTokens(completionTokens);
      message.setLatencyMs(latencyMs);
      messages.insert(message);
      saved = true;
      return message.getId();
    }

    private void emit(String event, Object data) {
      try {
        sink.send(event, json.writeValueAsString(data));
      } catch (IOException e) {
        throw new ClientGone();
      }
    }

    private long elapsedMillis() {
      return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt);
    }
  }

  /** 非负、在 int 范围内的整数；其他一律是 null（用量缺失不能记成 0，沿用 ADR 0005）。 */
  private static Integer nonNegativeInt(JsonNode node) {
    if (node.isIntegralNumber() && node.canConvertToInt() && node.asInt() >= 0) {
      return node.asInt();
    }
    return null;
  }
}
