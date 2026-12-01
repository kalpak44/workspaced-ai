package io.github.kalpak44.workspacedai.agenthub.events;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.function.LongSupplier;
import org.springframework.stereotype.Component;

/** Retained across reconnects; a full map refuses new buckets until a full allowance can expire. */
@Component
public class EventRateLimiter {
  private static final long REFILL_NANOS = 100_000_000L;
  private static final long FULL_NANOS = 50 * REFILL_NANOS;
  private final Map<UUID, Bucket> buckets = new HashMap<>();
  private final LongSupplier ticker;
  private final int capacity;

  public EventRateLimiter() {
    this(System::nanoTime, 10_000);
  }

  EventRateLimiter(LongSupplier ticker, int capacity) {
    this.ticker = ticker;
    this.capacity = capacity;
  }

  /** Zero accepts; a positive value is the minimum retry delay in milliseconds. */
  public synchronized long retryAfterMs(UUID vmId) {
    long now = ticker.getAsLong();
    var bucket = buckets.get(vmId);
    if (bucket == null) {
      if (buckets.size() >= capacity) {
        buckets.values().removeIf(b -> now - b.updated >= FULL_NANOS);
        if (buckets.size() >= capacity) return 100;
      }
      bucket = new Bucket(now);
      buckets.put(vmId, bucket);
    }
    bucket.tokens = Math.min(50, bucket.tokens + (double) (now - bucket.updated) / REFILL_NANOS);
    bucket.updated = now;
    if (bucket.tokens < 1) return Math.max(100, (long) Math.ceil((1 - bucket.tokens) * 100));
    bucket.tokens--;
    return 0;
  }

  private static final class Bucket {
    double tokens = 50;
    long updated;

    Bucket(long now) {
      updated = now;
    }
  }
}
