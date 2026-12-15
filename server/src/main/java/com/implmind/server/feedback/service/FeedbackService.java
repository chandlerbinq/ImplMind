package com.implmind.server.feedback.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.implmind.server.chat.entity.Message;
import com.implmind.server.common.exception.BusinessException;
import com.implmind.server.common.exception.ErrorCode;
import com.implmind.server.common.text.TextChecks;
import com.implmind.server.feedback.dto.FeedbackRequest;
import com.implmind.server.feedback.dto.FeedbackView;
import com.implmind.server.feedback.entity.Feedback;
import com.implmind.server.feedback.mapper.FeedbackMapper;
import com.implmind.server.feedback.mapper.FeedbackTarget;
import com.implmind.server.security.AuthUser;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/** 对回答点赞或点踩（ARCHITECTURE.md 5.3，约定见 docs/adr/0013-conversations-and-chat-forwarding.md）。 */
@Service
public class FeedbackService {

  private static final Logger log = LoggerFactory.getLogger(FeedbackService.class);

  private final FeedbackMapper feedbacks;

  public FeedbackService(FeedbackMapper feedbacks) {
    this.feedbacks = feedbacks;
  }

  /**
   * 提交反馈；同一条消息再次提交是更新。
   *
   * @throws BusinessException 40001 评分不是 1 或 -1、评论含非法字符，或消息不是成功的回答；40400 消息不存在或不是自己会话里的
   */
  public FeedbackView submit(AuthUser user, long messageId, FeedbackRequest request) {
    int rating = request.rating();
    if (rating != 1 && rating != -1) {
      throw new BusinessException(ErrorCode.VALIDATION_FAILED, "rating 只能是 1 或 -1");
    }
    String comment = request.comment() == null ? null : request.comment().strip();
    if (comment != null && TextChecks.hasIllegalChars(comment)) {
      throw new BusinessException(ErrorCode.VALIDATION_FAILED, "评论含有非法字符");
    }
    if (comment != null && comment.isEmpty()) {
      comment = null;
    }

    FeedbackTarget target = feedbacks.findTarget(messageId, user.id());
    if (target == null) {
      throw new BusinessException(ErrorCode.NOT_FOUND);
    }
    if (!Message.ROLE_ASSISTANT.equals(target.role) || !Message.STATUS_OK.equals(target.status)) {
      throw new BusinessException(ErrorCode.VALIDATION_FAILED, "只能评价已完成的回答");
    }

    feedbacks.upsert(messageId, user.id(), rating, comment);
    log.info("提交反馈 messageId={} rating={}", messageId, rating);
    return FeedbackView.of(
        feedbacks.selectOne(
            new LambdaQueryWrapper<Feedback>().eq(Feedback::getMessageId, messageId)));
  }
}
