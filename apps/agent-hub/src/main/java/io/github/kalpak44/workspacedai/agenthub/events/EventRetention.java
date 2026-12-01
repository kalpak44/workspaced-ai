package io.github.kalpak44.workspacedai.agenthub.events;

import java.time.Clock;
import java.time.Duration;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class EventRetention {
  private final VmEventRepository events;
  private final Clock clock;

  public EventRetention(VmEventRepository events, Clock clock) {
    this.events = events;
    this.clock = clock;
  }

  @Scheduled(cron = "0 0 3 * * *", zone = "UTC")
  @SchedulerLock(
      name = "agent-hub-event-retention",
      lockAtLeastFor = "PT23H",
      lockAtMostFor = "PT24H")
  @Transactional
  public void deleteProcessed() {
    events.deleteProcessedBefore(clock.instant().minus(Duration.ofDays(7)));
  }
}
