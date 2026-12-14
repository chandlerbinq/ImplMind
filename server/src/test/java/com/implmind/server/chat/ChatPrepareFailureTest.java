package com.implmind.server.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.implmind.server.ApiTestSupport;
import com.implmind.server.chat.entity.Conversation;
import com.implmind.server.chat.entity.Message;
import com.implmind.server.chat.mapper.ConversationMapper;
import com.implmind.server.chat.mapper.MessageMapper;
import com.implmind.server.chat.service.AiChatClient;
import com.implmind.server.chat.service.ChatLock;
import com.implmind.server.chat.service.ChatRateLimiter;
import com.implmind.server.chat.service.ChatService;
import com.implmind.server.chat.service.ConversationService;
import com.implmind.server.kb.KbRole;
import com.implmind.server.kb.service.KbAccessService;
import com.implmind.server.security.AuthUser;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.PlatformTransactionManager;

/** 预检通过、拿到会话锁之后保存提问失败：锁必须释放，否则这个会话要等锁过期才能再提问。 */
class ChatPrepareFailureTest extends ApiTestSupport {

  @Autowired ChatLock chatLock;
  @Autowired PlatformTransactionManager txManager;

  @Test
  void aFailureWhileSavingTheQuestionReleasesTheConversationLock() {
    ConversationService conversations = mock(ConversationService.class);
    Conversation conversation = new Conversation();
    conversation.setKbIds(List.of(1L));
    when(conversations.requireOwned(any(), org.mockito.ArgumentMatchers.eq(7L)))
        .thenReturn(conversation);
    KbAccessService access = mock(KbAccessService.class);
    when(access.accessible(any())).thenReturn(Map.of(1L, KbRole.VIEWER));
    ChatRateLimiter limiter = mock(ChatRateLimiter.class);
    when(limiter.tryAcquire(any(Long.class))).thenReturn(true);
    MessageMapper messages = mock(MessageMapper.class);
    doReturn(new Page<Message>()).when(messages).selectPage(any(), any());
    doThrow(new IllegalStateException("数据库不可用")).when(messages).insert(any(Message.class));
    ChatService service =
        new ChatService(
            conversations,
            access,
            limiter,
            chatLock,
            messages,
            mock(ConversationMapper.class),
            mock(AiChatClient.class),
            json,
            txManager);
    AuthUser user = new AuthUser(1, "alice", "ALICE", null, "MEMBER");

    assertThatThrownBy(() -> service.prepare(user, 7, "问题"))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage("数据库不可用");

    assertThat(redis.hasKey("chat:lock:7")).as("锁应当已释放").isFalse();
    assertThat(chatLock.tryAcquire(7)).isPresent();
  }
}
