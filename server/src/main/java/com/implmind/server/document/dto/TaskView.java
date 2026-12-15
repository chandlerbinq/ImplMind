package com.implmind.server.document.dto;

import com.implmind.server.document.entity.IngestTask;

public record TaskView(String id, String action, String status) {

  public static TaskView of(IngestTask task) {
    return new TaskView(Long.toString(task.getId()), task.getAction(), task.getStatus());
  }
}
