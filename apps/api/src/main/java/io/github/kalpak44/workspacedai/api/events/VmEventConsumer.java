package io.github.kalpak44.workspacedai.api.events;

import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import net.javacrumbs.shedlock.core.LockConfiguration;
import net.javacrumbs.shedlock.core.LockProvider;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Short row claims and completions surround network calls; a fixed ShedLock lease fences replicas.
 */
@Component
class VmEventConsumer {
  private static final Logger LOG = LoggerFactory.getLogger(VmEventConsumer.class);
  private static final int MAX_TRACKED = 1_000;
  private final VmEventStore store;
  private final VmEventHandler handler;
  private final LockProvider locks;
  private final EventFeatures features;
  private final MeterRegistry metrics;
  private final Clock clock;
  private final Map<String, Attempt> attempts = new HashMap<>();
  private String cursor = "";

  private static class Attempt {
    private int failures;
    private VmEventHandler.Prepared prepared;
  }

  VmEventConsumer(
      VmEventStore store,
      VmEventHandler handler,
      LockProvider locks,
      EventFeatures features,
      MeterRegistry metrics,
      Clock clock) {
    this.store = store;
    this.handler = handler;
    this.locks = locks;
    this.features = features;
    this.metrics = metrics;
    this.clock = clock;
  }

  @Scheduled(fixedDelay = 30, timeUnit = TimeUnit.SECONDS)
  synchronized void poll() {
    if (!features.eventsV1()) return;
    try {
      drain();
    } catch (RuntimeException e) {
      LOG.warn("Could not consume VM events; next notification or poll will retry", e);
    }
  }

  private void drain() {
    // One fixed name bounds ShedLock's name cache. Reacquire for each row so a slow batch cannot
    // outlive its lease. It holds no database connection or transaction during handler calls.
    for (int i = 0; i < 100; i++) {
      var lock =
          locks.lock(
              new LockConfiguration(
                  clock.instant(), "api-vm-event", Duration.ofMinutes(10), Duration.ZERO));
      if (lock.isEmpty()) return;
      try {
        var claimed = store.claim(cursor, features.harnessEventsV1());
        if (claimed.isEmpty()) {
          cursor = "";
          return;
        }
        var event = claimed.get();
        cursor = event.getId();
        handle(event);
      } finally {
        lock.get().unlock();
      }
    }
  }

  private void handle(VmEventEntity event) {
    var attempt = attempts.get(event.getId());
    if (attempt == null) {
      if (attempts.size() >= MAX_TRACKED) {
        LOG.error("VM event retry tracking is full; leaving event {} unprocessed", event.getId());
        return;
      }
      attempt = new Attempt();
      attempts.put(event.getId(), attempt);
    }
    if (attempt.failures >= 5) return;
    try {
      if (attempt.prepared == null) attempt.prepared = handler.prepare(event);
      handler.deliver(event, attempt.prepared);
      store.processed(event.getId(), attempt.prepared);
      attempts.remove(event.getId());
      count(event, "ok");
      var lag = Duration.between(event.getReceivedAt(), clock.instant());
      metrics.timer("control.plane.events.lag").record(lag.isNegative() ? Duration.ZERO : lag);
    } catch (RuntimeException e) {
      attempt.failures++;
      var outcome = attempt.failures >= 5 ? "failed" : "retry";
      count(event, outcome);
      // There is no error column in vm_event. Never mark an unsuccessful handler processed.
      LOG.warn(
          "VM event {} type {} outcome {} after {} failures; row remains unprocessed",
          event.getId(),
          event.getType(),
          outcome,
          attempt.failures);
    }
  }

  private void count(VmEventEntity event, String outcome) {
    var type =
        switch (event.getType()) {
          case "event.firewall.request",
              "event.files.changed",
              "event.services.status",
              "event.task.due",
              "event.harness.completion",
              "event.harness.profile" ->
              event.getType();
          default -> "other";
        };
    metrics.counter("control.plane.events.processed", "type", type, "outcome", outcome).increment();
  }
}
