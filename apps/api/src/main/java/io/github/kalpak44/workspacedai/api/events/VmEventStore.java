package io.github.kalpak44.workspacedai.api.events;

import java.time.Clock;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class VmEventStore {
  private final VmEventRepository events;
  private final Clock clock;

  public VmEventStore(VmEventRepository events, Clock clock) {
    this.events = events;
    this.clock = clock;
  }

  @Transactional
  public Optional<VmEventEntity> claim(String after) {
    return events.claimNext(after);
  }

  @Transactional(readOnly = true)
  public boolean taskProcessed(UUID vm, String task, Instant minute) {
    return events.taskProcessed(vm, task, minute);
  }

  @Transactional(readOnly = true)
  public boolean taskPendingBefore(VmEventEntity event, String task, Instant minute) {
    return events.taskPendingBefore(
        event.getVmId(), task, minute, event.getReceivedAt(), event.getId());
  }

  @Transactional
  public Optional<VmEventEntity> claim(String after, boolean harnessEvents) {
    return events.claimNext(after, harnessEvents);
  }

  @Transactional
  public void processed(String id, VmEventHandler.Prepared prepared) {
    var event = events.findById(id).orElseThrow();
    if (event.getProcessedAt() != null) return;
    event.processed(clock.instant());
    if (prepared.area() != null) {
      events.notifyFilesChanged(prepared.workspaceId() + ":" + prepared.area() + ":" + id);
    }
  }
}
