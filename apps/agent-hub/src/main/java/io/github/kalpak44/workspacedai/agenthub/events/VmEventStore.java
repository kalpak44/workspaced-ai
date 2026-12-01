package io.github.kalpak44.workspacedai.agenthub.events;

import io.github.kalpak44.workspacedai.agenthub.control.EnvelopeCodec.Envelope;
import java.time.Clock;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class VmEventStore {
  public enum Outcome {
    STORED,
    DUPLICATE,
    CONFLICT
  }

  private final VmEventRepository events;
  private final Clock clock;

  public VmEventStore(VmEventRepository events, Clock clock) {
    this.events = events;
    this.clock = clock;
  }

  @Transactional
  public Outcome accept(UUID vmId, Envelope event) {
    var payload = event.payload().toString();
    if (events.insert(event.id(), vmId, event.type(), payload, clock.instant()) == 0) {
      return events.matches(event.id(), vmId, event.type(), payload)
          ? Outcome.DUPLICATE
          : Outcome.CONFLICT;
    }
    events.notifyStored(event.id());
    return Outcome.STORED;
  }
}
