package com.implmind.server.document.service;

import com.implmind.server.document.IngestProperties;
import com.implmind.server.document.entity.IngestTask;
import com.implmind.server.document.mapper.IngestTaskMapper;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 补偿投递（ARCHITECTURE.md 5.6，简化版 Outbox，规则见 ADR 0012）：数据库里有任务，最终就一定会被投递。
 *
 * <p>没有分布式锁，只部署一个 Java 实例；多实例时重复投递无害（Worker 靠条件更新认领任务），只是白做。
 */
@Component
public class IngestCompensator {

  private static final Logger log = LoggerFactory.getLogger(IngestCompensator.class);

  private final IngestTaskMapper tasks;
  private final IngestPublisher publisher;
  private final IngestProperties props;

  public IngestCompensator(
      IngestTaskMapper tasks, IngestPublisher publisher, IngestProperties props) {
    this.tasks = tasks;
    this.publisher = publisher;
    this.props = props;
  }

  @Scheduled(
      fixedDelayString = "${implmind.ingest.compensation-interval:PT5M}",
      initialDelayString = "${implmind.ingest.compensation-interval:PT5M}")
  public void run() {
    try {
      republishPending();
    } catch (RuntimeException e) {
      // 定时任务里的异常不能向外抛：抛出去会让整个调度停下来
      log.warn("补偿投递失败：{}", e.getClass().getSimpleName());
    }
  }

  /** 重新投递还没投递成功的任务，返回成功投递的个数。 */
  public int republishPending() {
    List<IngestTask> pending =
        tasks.findUnpublished(
            props.compensationMinAge().toMillis() / 1000.0, props.compensationBatch());
    int published = 0;
    for (IngestTask task : pending) {
      if (publisher.publish(task.getId())) {
        published++;
      }
    }
    if (!pending.isEmpty()) {
      log.info("补偿投递：待投递 {} 个，成功 {} 个", pending.size(), published);
    }
    return published;
  }
}
