package com.implmind.server.chat.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.implmind.server.common.mybatis.JsonbTypeHandler;
import java.time.OffsetDateTime;
import tools.jackson.databind.JsonNode;

/**
 * 对应 {@code message} 表。{@code citations} 是 SSE {@code citations} 事件里的 {@code items} 数组（ADR 0013）。
 *
 * <p>{@link #toString()} 不输出内容：消息正文和引用可能含客户现场的敏感信息，不能被日志带出去。
 */
@TableName(value = "message", autoResultMap = true)
public class Message {

  public static final String ROLE_USER = "user";
  public static final String ROLE_ASSISTANT = "assistant";
  public static final String STATUS_OK = "OK";
  public static final String STATUS_ERROR = "ERROR";

  @TableId(type = IdType.AUTO)
  private Long id;

  private Long conversationId;
  private String role;
  private String content;

  @TableField(typeHandler = JsonbTypeHandler.class)
  private JsonNode citations;

  private Integer promptTokens;
  private Integer completionTokens;
  private Integer latencyMs;
  private String status;
  private OffsetDateTime createdAt;
  private OffsetDateTime updatedAt;

  public Long getId() {
    return id;
  }

  public void setId(Long id) {
    this.id = id;
  }

  public Long getConversationId() {
    return conversationId;
  }

  public void setConversationId(Long conversationId) {
    this.conversationId = conversationId;
  }

  public String getRole() {
    return role;
  }

  public void setRole(String role) {
    this.role = role;
  }

  public String getContent() {
    return content;
  }

  public void setContent(String content) {
    this.content = content;
  }

  public JsonNode getCitations() {
    return citations;
  }

  public void setCitations(JsonNode citations) {
    this.citations = citations;
  }

  public Integer getPromptTokens() {
    return promptTokens;
  }

  public void setPromptTokens(Integer promptTokens) {
    this.promptTokens = promptTokens;
  }

  public Integer getCompletionTokens() {
    return completionTokens;
  }

  public void setCompletionTokens(Integer completionTokens) {
    this.completionTokens = completionTokens;
  }

  public Integer getLatencyMs() {
    return latencyMs;
  }

  public void setLatencyMs(Integer latencyMs) {
    this.latencyMs = latencyMs;
  }

  public String getStatus() {
    return status;
  }

  public void setStatus(String status) {
    this.status = status;
  }

  public OffsetDateTime getCreatedAt() {
    return createdAt;
  }

  public void setCreatedAt(OffsetDateTime createdAt) {
    this.createdAt = createdAt;
  }

  public OffsetDateTime getUpdatedAt() {
    return updatedAt;
  }

  public void setUpdatedAt(OffsetDateTime updatedAt) {
    this.updatedAt = updatedAt;
  }

  @Override
  public String toString() {
    return "Message{id=" + id + ", conversationId=" + conversationId + ", role=" + role + "}";
  }
}
