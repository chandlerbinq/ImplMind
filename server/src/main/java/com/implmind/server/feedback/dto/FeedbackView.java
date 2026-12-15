package com.implmind.server.feedback.dto;

import com.implmind.server.feedback.entity.Feedback;

public record FeedbackView(String messageId, int rating, String comment) {

  public static FeedbackView of(Feedback feedback) {
    return new FeedbackView(
        Long.toString(feedback.getMessageId()), feedback.getRating(), feedback.getComment());
  }
}
