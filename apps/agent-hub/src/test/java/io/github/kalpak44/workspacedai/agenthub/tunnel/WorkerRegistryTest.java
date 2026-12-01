package io.github.kalpak44.workspacedai.agenthub.tunnel;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import io.github.kalpak44.workspacedai.agenthub.AgentHubProperties;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.net.URI;
import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

class WorkerRegistryTest {
  final SimpleMeterRegistry meters = new SimpleMeterRegistry();
  final WorkerRegistry registry =
      new WorkerRegistry(
          new AgentHubProperties(
              URI.create("http://localhost"),
              Duration.ofMinutes(30),
              Duration.ofSeconds(60),
              Duration.ofSeconds(10),
              Duration.ZERO,
              64,
              Duration.ofMinutes(1)),
          meters);
  final UUID vm = UUID.randomUUID();

  @Test
  void countsEachLocalHttpAndSocketDispatchOnce() {
    dispatch("http", false);
    dispatch("ws", false);
    assertThat(
            meters
                .get("agent.hub.tunnel.exchanges")
                .tags("kind", "http", "outcome", "sent")
                .counter()
                .count())
        .isEqualTo(1);
    assertThat(
            meters
                .get("agent.hub.tunnel.exchanges")
                .tags("kind", "ws", "outcome", "sent")
                .counter()
                .count())
        .isEqualTo(1);
    assertThat(meters.getMeters()).allSatisfy(m -> assertThat(m.getId().getTags()).hasSize(2));
  }

  @Test
  void countsADeadWorkerDispatchButNotWaitingWithoutAWorker() {
    dispatch("http", true);
    assertThat(
            meters
                .get("agent.hub.tunnel.exchanges")
                .tags("kind", "http", "outcome", "send_failed")
                .counter()
                .count())
        .isEqualTo(1);
    assertThat(meters.find("agent.hub.tunnel.exchanges").tag("outcome", "sent").counter()).isNull();
    assertThat(
            registry.tryStart(
                vm,
                mock(WorkerListener.class),
                JsonMapper.builder().build().createObjectNode().put("type", "http"),
                Duration.ZERO))
        .isEmpty();
    assertThat(meters.getMeters()).hasSize(1);
  }

  private void dispatch(String kind, boolean fail) {
    var worker = mock(Worker.class);
    when(worker.vmId()).thenReturn(vm);
    var listener = mock(WorkerListener.class);
    var head = JsonMapper.builder().build().createObjectNode().put("type", kind);
    if (fail) {
      try {
        doThrow(new IOException("closed")).when(worker).start(listener, head);
      } catch (IOException e) {
        throw new AssertionError(e);
      }
    }
    registry.add(worker);
    var result = registry.tryStart(vm, listener, head, Duration.ZERO);
    assertThat(result.isPresent()).isEqualTo(!fail);
  }
}
