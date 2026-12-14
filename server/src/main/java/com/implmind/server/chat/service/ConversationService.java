package com.implmind.server.chat.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.implmind.server.chat.dto.ConversationView;
import com.implmind.server.chat.dto.CreateConversationRequest;
import com.implmind.server.chat.dto.MessageView;
import com.implmind.server.chat.entity.Conversation;
import com.implmind.server.chat.entity.Message;
import com.implmind.server.chat.mapper.ConversationMapper;
import com.implmind.server.chat.mapper.MessageMapper;
import com.implmind.server.common.exception.BusinessException;
import com.implmind.server.common.exception.ErrorCode;
import com.implmind.server.common.response.PageResponse;
import com.implmind.server.kb.service.KbAccessService;
import com.implmind.server.security.AuthUser;
import java.util.LinkedHashSet;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * 会话与消息历史（ARCHITECTURE.md 5.3，约定见 docs/adr/0013-conversations-and-chat-forwarding.md）。
 *
 * <p>会话是个人数据：只有主人能访问，别人的、不存在的、已删除的一律 40400，ADMIN 也一样。
 */
@Service
public class ConversationService {

  private static final Logger log = LoggerFactory.getLogger(ConversationService.class);

  /** conversation.title 是 varchar(200)。 */
  static final int MAX_TITLE_CHARS = 200;

  private final ConversationMapper conversations;
  private final MessageMapper messages;
  private final KbAccessService access;

  public ConversationService(
      ConversationMapper conversations, MessageMapper messages, KbAccessService access) {
    this.conversations = conversations;
    this.messages = messages;
    this.access = access;
  }

  public ConversationView create(AuthUser user, CreateConversationRequest request) {
    // 去重并保持顺序；每个库都要求调用者是成员（MEMBER 对不存在的库同样得到 40301，ADMIN 得到 40402）
    List<Long> kbIds = List.copyOf(new LinkedHashSet<>(request.kbIds()));
    for (long kbId : kbIds) {
      access.requireMember(user, kbId);
    }
    Conversation conversation = new Conversation();
    conversation.setUserId(user.id());
    conversation.setTitle(ChatText.singleLine(request.title(), MAX_TITLE_CHARS));
    conversation.setKbIds(kbIds);
    conversations.insert(conversation);
    log.info("创建会话 conversationId={} kbCount={}", conversation.getId(), kbIds.size());
    // 重新读取：created_at 由数据库生成
    return ConversationView.of(conversations.selectById(conversation.getId()));
  }

  /** 我的会话，最近有活动的在前。 */
  public PageResponse<ConversationView> list(AuthUser user, int page, int size) {
    Page<Conversation> result =
        conversations.selectPage(
            new Page<>(page, size),
            new LambdaQueryWrapper<Conversation>()
                .eq(Conversation::getUserId, user.id())
                .last("ORDER BY COALESCE(updated_at, created_at) DESC, id DESC"));
    return PageResponse.of(result, ConversationView::of);
  }

  public PageResponse<MessageView> messages(
      AuthUser user, long conversationId, int page, int size) {
    requireOwned(user, conversationId);
    Page<Message> result =
        messages.selectPage(
            new Page<>(page, size),
            new LambdaQueryWrapper<Message>()
                .eq(Message::getConversationId, conversationId)
                .orderByAsc(Message::getId));
    return PageResponse.of(result, MessageView::of);
  }

  /** 软删除；消息和反馈保留。 */
  public void delete(AuthUser user, long conversationId) {
    int deleted =
        conversations.delete(
            new LambdaQueryWrapper<Conversation>()
                .eq(Conversation::getId, conversationId)
                .eq(Conversation::getUserId, user.id()));
    if (deleted == 0) {
      throw new BusinessException(ErrorCode.NOT_FOUND);
    }
    log.info("删除会话 conversationId={}", conversationId);
  }

  /** 会话必须属于该用户且未删除，否则 40400。 */
  public Conversation requireOwned(AuthUser user, long conversationId) {
    Conversation conversation =
        conversations.selectOne(
            new LambdaQueryWrapper<Conversation>()
                .eq(Conversation::getId, conversationId)
                .eq(Conversation::getUserId, user.id()));
    if (conversation == null) {
      throw new BusinessException(ErrorCode.NOT_FOUND);
    }
    return conversation;
  }
}
