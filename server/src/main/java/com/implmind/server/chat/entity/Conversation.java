package com.implmind.server.chat.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.implmind.server.common.mybatis.BigintArrayTypeHandler;
import java.time.OffsetDateTime;
import java.util.List;

/** 对应 {@code conversation} 表。{@code kbIds} 是创建时固定的检索范围（ARCHITECTURE.md 7.3）。 */
@TableName(value = "conversation", autoResultMap = true)
public class Conversation {

  @TableId(type = IdType.AUTO)
  private Long id;

  private Long userId;
  private String title;

  @TableField(typeHandler = BigintArrayTypeHandler.class)
  private List<Long> kbIds;

  private Boolean deleted;
  private OffsetDateTime createdAt;
  private OffsetDateTime updatedAt;

  public Long getId() {
    return id;
  }

  public void setId(Long id) {
    this.id = id;
  }

  public Long getUserId() {
    return userId;
  }

  public void setUserId(Long userId) {
    this.userId = userId;
  }

  public String getTitle() {
    return title;
  }

  public void setTitle(String title) {
    this.title = title;
  }

  public List<Long> getKbIds() {
    return kbIds;
  }

  public void setKbIds(List<Long> kbIds) {
    this.kbIds = kbIds;
  }

  public Boolean getDeleted() {
    return deleted;
  }

  public void setDeleted(Boolean deleted) {
    this.deleted = deleted;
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
    return "Conversation{id=" + id + ", userId=" + userId + "}";
  }
}
