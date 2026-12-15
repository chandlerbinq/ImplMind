package com.implmind.server.document.service;

import com.implmind.server.document.IngestProperties;
import com.implmind.server.document.entity.Document;
import com.implmind.server.document.entity.IngestTask;
import com.implmind.server.document.mapper.DocumentMapper;
import com.implmind.server.document.mapper.IngestTaskMapper;
import java.util.LinkedHashMap;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.connection.stream.RecordId;
import org.springframework.data.redis.connection.stream.StreamRecords;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

/**
 * 把入库任务投递到 Redis Stream（ARCHITECTURE.md 5.6，规则见 ADR 0012）。
 *
 * <p>尽力而为：投递失败只记日志，任务仍在数据库里（{@code published_at} 为空），由补偿任务重新投递。
 */
@Component
public class IngestPublisher {

  private static final Logger log = LoggerFactory.getLogger(IngestPublisher.class);

  private final StringRedisTemplate redis;
  private final IngestTaskMapper tasks;
  private final DocumentMapper documents;
  private final IngestProperties props;

  public IngestPublisher(
      StringRedisTemplate redis,
      IngestTaskMapper tasks,
      DocumentMapper documents,
      IngestProperties props) {
    this.redis = redis;
    this.tasks = tasks;
    this.documents = documents;
    this.props = props;
  }

  /** 投递一个任务；返回是否投递成功。必须在创建任务的数据库事务提交之后调用。 */
  public boolean publish(long taskId) {
    try {
      IngestTask task = tasks.selectById(taskId);
      if (task == null) {
        return false;
      }
      RecordId id =
          redis
              .opsForStream()
              .add(
                  StreamRecords.string(message(task)).withStreamKey(props.stream()),
                  org.springframework.data.redis.connection.RedisStreamCommands.XAddOptions.maxlen(
                          props.streamMaxLen())
                      .approximateTrimming(true));
      if (id == null) {
        return false;
      }
    } catch (RuntimeException e) {
      // 异常消息可能带 Redis 地址等信息，只记类型
      log.warn("投递入库任务失败 taskId={}：{}", taskId, e.getClass().getSimpleName());
      return false;
    }
    try {
      tasks.markPublished(taskId);
    } catch (RuntimeException e) {
      // 已经投出去了，只是没记下来：补偿会再投一次，Worker 对重复消息无害
      log.warn("记录投递时间失败 taskId={}：{}", taskId, e.getClass().getSimpleName());
    }
    return true;
  }

  /** 各动作的消息字段（5.6）。 */
  Map<String, String> message(IngestTask task) {
    Map<String, String> fields = new LinkedHashMap<>();
    fields.put("taskId", Long.toString(task.getId()));
    fields.put("action", task.getAction());
    if (task.getDocId() != null) {
      fields.put("docId", Long.toString(task.getDocId()));
    }
    fields.put("kbId", Long.toString(task.getKbId()));
    if (("index".equals(task.getAction()) || "reindex".equals(task.getAction()))
        && task.getDocId() != null) {
      Document info = documents.findFileInfo(task.getDocId());
      if (info != null) {
        fields.put("filePath", info.getStoragePath());
        fields.put("fileHash", info.getFileHash());
      }
    }
    return fields;
  }
}
