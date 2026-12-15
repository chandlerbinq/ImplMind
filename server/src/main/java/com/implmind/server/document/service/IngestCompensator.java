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

  /**
   * 重新投递两类任务，一轮合计最多 {@code compensationBatch} 个，返回成功投递的个数：
   *
   * <ol>
   *   <li>还没投递成功的（{@code XADD} 没成功，或没来得及写 {@code published_at}）；
   *   <li>已经投递、却过了 {@code republishAfter} 仍是 PENDING 的（消息在 Worker 认领之前丢了，ADR 0016 I5）。重投之后刷新投递时间。
   * </ol>
   */
  public int republishPending() {
    int batch = props.compensationBatch();
    List<IngestTask> unpublished =
        tasks.findUnpublished(props.compensationMinAge().toMillis() / 1000.0, batch);
    List<IngestTask> lost =
        unpublished.size() >= batch
            ? List.of()
            : tasks.findPublishedButStillPending(
                props.republishAfter().toMillis() / 1000.0, batch - unpublished.size());

    int published = 0;
    for (IngestTask task : unpublished) {
      if (publisher.publish(task.getId())) {
        published++;
      }
    }
    int republished = 0;
    for (IngestTask task : lost) {
      if (publisher.publish(task.getId())) {
        tasks.refreshPublishedAt(task.getId());
        republished++;
      }
    }
    if (!unpublished.isEmpty() || !lost.isEmpty()) {
      log.info(
          "补偿投递：未投递 {} 个，成功 {} 个；已投递但长时间仍是 PENDING {} 个，成功 {} 个",
          unpublished.size(),
          published,
          lost.size(),
          republished);
    }
    return published + republished;
  }
}
