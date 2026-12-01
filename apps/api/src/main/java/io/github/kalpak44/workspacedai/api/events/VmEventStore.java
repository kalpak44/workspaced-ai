package io.github.kalpak44.workspacedai.api.events;

import java.time.Clock;
import java.util.Optional;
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
