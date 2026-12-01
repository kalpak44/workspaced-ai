package io.github.kalpak44.workspacedai.agenthub.agent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import io.github.kalpak44.workspacedai.agenthub.MutableClock;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

class LastSeenWriterTest {

  final AgentStore store = mock(AgentStore.class);
  final MutableClock clock = new MutableClock(Instant.parse("2026-11-14T10:00:00Z"));
  final SimpleMeterRegistry meters = new SimpleMeterRegistry();
  final UUID vm = UUID.randomUUID();

  @Test
  void usesTheConfiguredInterval() {
    var writer = new LastSeenWriter(store, clock, Duration.ofSeconds(5), meters);
    writer.touch(vm);
    clock.advance(Duration.ofSeconds(4));
    writer.touch(vm);
    clock.advance(Duration.ofSeconds(1));
    writer.touch(vm);
    verify(store, times(2)).touch(any(), any());
    assertThat(meters.get("agent.hub.touch.writes").counter().count()).isEqualTo(2);
    assertThat(meters.get("agent.hub.touch.skipped").counter().count()).isEqualTo(1);
  }

  @Test
  void retriesFailedWritesWithoutCountingThem() {
    var writer = new LastSeenWriter(store, clock, Duration.ofMinutes(1), meters);
    doThrow(new IllegalStateException("database unavailable"))
        .doNothing()
        .when(store)
        .touch(any(), any());
    assertThatThrownBy(() -> writer.touch(vm)).isInstanceOf(IllegalStateException.class);
    assertThat(meters.get("agent.hub.touch.writes").counter().count()).isZero();
    assertThat(meters.get("agent.hub.touch.skipped").counter().count()).isZero();
    writer.touch(vm);
    writer.touch(vm);
    verify(store, times(2)).touch(any(), any());
    assertThat(meters.get("agent.hub.touch.writes").counter().count()).isEqualTo(1);
    assertThat(meters.get("agent.hub.touch.skipped").counter().count()).isEqualTo(1);
  }

  @Test
  void boundsTheCacheAndRemovesExpiredEntriesOnAWrite() {
    var writer = new LastSeenWriter(store, clock, Duration.ofMinutes(1), meters);
    for (var i = 0; i < 10_001; i++) writer.touch(UUID.randomUUID());
    var cached = (Map<?, ?>) ReflectionTestUtils.getField(writer, "written");
    assertThat(cached).hasSize(10_000);
    clock.advance(Duration.ofMinutes(1));
    writer.touch(vm);
    assertThat(cached).hasSize(1);
  }

  @Test
  void zeroIntervalWritesEveryTimeAndNegativeIntervalsAreRefused() {
    var writer = new LastSeenWriter(store, clock, Duration.ZERO, meters);
    writer.touch(vm);
    writer.touch(vm);
    verify(store, times(2)).touch(any(), any());
    assertThatThrownBy(() -> new LastSeenWriter(store, clock, Duration.ofSeconds(-1), meters))
        .isInstanceOf(IllegalArgumentException.class);
  }
}
