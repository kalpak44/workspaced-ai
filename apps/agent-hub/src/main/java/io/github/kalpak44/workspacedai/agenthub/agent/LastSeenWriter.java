package io.github.kalpak44.workspacedai.agenthub.agent;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** Remembers successful last-seen writes in this hub only; authentication is never cached. */
final class LastSeenWriter {

  private static final int MAX_ENTRIES = 10_000;

  private final ConcurrentHashMap<UUID, Instant> written = new ConcurrentHashMap<>();
  private final AgentStore store;
  private final Clock clock;
  private final Duration interval;
  private final Counter writes;
  private final Counter skipped;
  private volatile Instant lastEviction = Instant.MIN;

  LastSeenWriter(AgentStore store, Clock clock, Duration interval, MeterRegistry meters) {
    if (interval.isNegative()) {
      throw new IllegalArgumentException("touch interval must not be negative");
    }
    this.store = store;
    this.clock = clock;
    this.interval = interval;
    this.writes = meters.counter("agent.hub.touch.writes");
    this.skipped = meters.counter("agent.hub.touch.skipped");
  }

  void touch(UUID vmId) {
    // The usual skipped call needs no lock. Recheck under the per-key compute when a write is due.
    var previous = written.get(vmId);
    if (previous != null && previous.plus(interval).isAfter(clock.instant())) {
      skipped.increment();
      return;
    }
    var didWrite = new boolean[1];
    written.compute(
        vmId,
        (_, lastWrite) -> {
          var now = clock.instant();
          if (lastWrite != null && lastWrite.plus(interval).isAfter(now)) {
            skipped.increment();
            return lastWrite;
          }
          store.touch(vmId, now);
          writes.increment();
          didWrite[0] = true;
          // A failed store call leaves the previous entry untouched, so the next call retries.
          return now;
        });
    if (didWrite[0]) {
      evict(clock.instant());
    }
  }

  private void evict(Instant now) {
    // A full scan on every write grows with the square of the fleet; once an interval is enough.
    if (written.size() <= MAX_ENTRIES && now.isBefore(lastEviction.plus(interval))) return;
    lastEviction = now;
    var cutoff = now.minus(interval);
    written.forEach(
        (vmId, seenAt) -> {
          if (!seenAt.isAfter(cutoff)) written.remove(vmId, seenAt);
        });
    // At capacity, forgetting an arbitrary entry can permit an early write for that VM.
    // Conditional removal preserves any newer timestamp installed while this iterator runs.
    var entries = written.entrySet().iterator();
    while (written.size() > MAX_ENTRIES && entries.hasNext()) {
      var entry = entries.next();
      written.remove(entry.getKey(), entry.getValue());
    }
  }
}
