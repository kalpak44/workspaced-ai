package io.github.kalpak44.workspacedai.agenthub.control;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import io.github.kalpak44.workspacedai.agenthub.agent.AgentService;
import io.github.kalpak44.workspacedai.agenthub.agent.AgentService.Identity;
import io.github.kalpak44.workspacedai.agenthub.events.EventRateLimiter;
import io.github.kalpak44.workspacedai.agenthub.events.VmEventStore;
import io.github.kalpak44.workspacedai.agenthub.streams.StreamProperties;
import io.github.kalpak44.workspacedai.agenthub.vmmanager.Heartbeat;
import io.github.kalpak44.workspacedai.agenthub.vmmanager.VmManagerClient;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.ByteBuffer;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.web.socket.BinaryMessage;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.WebSocketSession;

class ControlConcurrencyTest {
  @Test
  void revocationClosesTheTransportWhileTheManagerHeartbeatCallIsStillBlocked() throws Exception {
    var agents = mock(AgentService.class);
    var store = mock(ConnectionStore.class);
    var session = mock(WebSocketSession.class);
    var vm = UUID.randomUUID();
    var identity = new Identity(vm, new byte[32]);
    var owner = new ConnectionStore.Owner(vm, "test", Instant.now());
    var attrs = new ConcurrentHashMap<String, Object>();
    attrs.put("control.identity", identity);
    var open = new AtomicBoolean(true);
    var closed = new AtomicReference<CloseStatus>();
    var meters = new SimpleMeterRegistry();
    var handler =
        new ControlSocketHandler(
            agents,
            store,
            new EnvelopeCodec(),
            ProtocolVectors.JSON,
            Clock.systemUTC(),
            meters,
            new ControlProperties("test"),
            new FeatureProperties(true, false, false, false, false, false, false),
            mock(VmEventStore.class),
            new EventRateLimiter(),
            mock(StateControl.class),
            new StreamProperties(128, Duration.ofSeconds(30), Duration.ofMinutes(10)),
            mock(VmManagerClient.class));
    when(session.getAttributes()).thenReturn(attrs);
    when(session.isOpen()).thenAnswer(_ -> open.get());
    when(store.claim(identity, "test")).thenReturn(owner);
    when(store.current(owner, identity)).thenReturn(true);
    when(store.hello(eq(owner), anyString(), anyList())).thenReturn(true);
    when(store.harnessEvents(owner, false)).thenReturn(true);
    doAnswer(
            call -> {
              closed.set(call.getArgument(0));
              open.set(false);
              handler.afterConnectionClosed(session, call.getArgument(0));
              return null;
            })
        .when(session)
        .close(any(CloseStatus.class));
    handler.start();
    handler.afterConnectionEstablished(session);
    handler.handleMessage(
        session,
        new BinaryMessage(
            ByteBuffer.wrap(
                HexFormat.of()
                    .parseHex(ProtocolVectors.ALL.path("frames").get(0).path("hex").asText()))));
    var entered = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    when(agents.heartbeat(eq(vm), any(byte[].class)))
        .thenAnswer(
            _ -> {
              entered.countDown();
              if (!release.await(5, TimeUnit.SECONDS))
                throw new AssertionError("heartbeat was not released");
              return new Heartbeat("READY", null);
            });
    var heartbeat =
        CompletableFuture.runAsync(
            () -> {
              try {
                handler.handleMessage(
                    session,
                    new BinaryMessage(
                        ByteBuffer.wrap(
                            HexFormat.of()
                                .parseHex(
                                    ProtocolVectors.ALL
                                        .path("frames")
                                        .get(1)
                                        .path("hex")
                                        .asText()))));
              } catch (Exception e) {
                throw new RuntimeException(e);
              }
            });
    try {
      assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
      when(store.live("test")).thenReturn(Map.of());
      handler.reconcile();
      assertThat(closed.get()).isEqualTo(CloseStatus.POLICY_VIOLATION);
      assertThat(heartbeat).isNotDone();
      assertThat(meters.get("agent.hub.control.connections").gauge().value()).isZero();
      verify(store).remove(owner);
    } finally {
      release.countDown();
      heartbeat.get(3, TimeUnit.SECONDS);
      handler.stop();
    }
  }
}
