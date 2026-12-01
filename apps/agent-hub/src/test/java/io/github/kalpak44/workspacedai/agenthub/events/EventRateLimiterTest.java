package io.github.kalpak44.workspacedai.agenthub.events;

import static org.assertj.core.api.Assertions.*;

import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

class EventRateLimiterTest {
  @Test
  void burstRefillAndPerVmIsolationUseMonotonicTime() {
    var ticker = new AtomicLong();
    var limiter = new EventRateLimiter(ticker::get, 10);
    var vm = UUID.randomUUID();
    for (int i = 0; i < 50; i++) assertThat(limiter.retryAfterMs(vm)).isZero();
    assertThat(limiter.retryAfterMs(vm)).isEqualTo(100);
    ticker.addAndGet(Duration.ofMillis(50).toNanos());
    assertThat(limiter.retryAfterMs(vm)).isEqualTo(100);
    ticker.addAndGet(Duration.ofMillis(50).toNanos());
    assertThat(limiter.retryAfterMs(vm)).isZero();
    assertThat(limiter.retryAfterMs(vm)).isEqualTo(100);
    assertThat(limiter.retryAfterMs(UUID.randomUUID())).isZero();
    ticker.addAndGet(Duration.ofHours(1).toNanos());
    for (int i = 0; i < 50; i++) assertThat(limiter.retryAfterMs(vm)).isZero();
    assertThat(limiter.retryAfterMs(vm)).isEqualTo(100);
  }

  @Test
  void fullMapFailsClosedUntilAnIdleBucketCanHaveItsFullAllowanceAgain() {
    var ticker = new AtomicLong();
    var limiter = new EventRateLimiter(ticker::get, 1);
    var first = UUID.randomUUID();
    var second = UUID.randomUUID();
    for (int i = 0; i < 50; i++) assertThat(limiter.retryAfterMs(first)).isZero();
    assertThat(limiter.retryAfterMs(second)).isEqualTo(100);
    assertThat(limiter.retryAfterMs(first)).isEqualTo(100);
    ticker.addAndGet(Duration.ofSeconds(5).toNanos());
    assertThat(limiter.retryAfterMs(second)).isZero();
    assertThat(limiter.retryAfterMs(first)).isEqualTo(100);
  }
}
