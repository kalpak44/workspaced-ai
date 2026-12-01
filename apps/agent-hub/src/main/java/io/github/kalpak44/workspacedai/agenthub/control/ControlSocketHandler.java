package io.github.kalpak44.workspacedai.agenthub.control;

import io.github.kalpak44.workspacedai.agenthub.agent.AgentService;
import io.github.kalpak44.workspacedai.agenthub.agent.AgentService.Identity;
import io.github.kalpak44.workspacedai.agenthub.agent.SignatureRefusedException;
import io.github.kalpak44.workspacedai.agenthub.agent.SignedRequest;
import io.github.kalpak44.workspacedai.agenthub.events.EventRateLimiter;
import io.github.kalpak44.workspacedai.agenthub.events.VmEventStore;
import io.github.kalpak44.workspacedai.agenthub.streams.StreamConnection;
import io.github.kalpak44.workspacedai.agenthub.streams.StreamProperties;
import io.github.kalpak44.workspacedai.agenthub.vmmanager.VmManagerClient;
import io.github.kalpak44.workspacedai.agenthub.vmmanager.VmNotFoundException;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.websocket.Session;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.http.server.ServletServerHttpRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.BinaryMessage;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.adapter.NativeWebSocketSession;
import org.springframework.web.socket.handler.AbstractWebSocketHandler;
import org.springframework.web.socket.server.HandshakeInterceptor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** The signed control upgrade, negotiation and lifetime. No legacy tunnel state is shared. */
@Component
public class ControlSocketHandler extends AbstractWebSocketHandler
    implements HandshakeInterceptor, SmartLifecycle {
  private static final Logger LOG = LoggerFactory.getLogger(ControlSocketHandler.class);
  private static final String IDENTITY = "control.identity";
  private static final String CONNECTION = "control.connection";
  private final AgentService agents;
  private final ConnectionStore store;
  private final EnvelopeCodec codec;
  private final JsonMapper json;
  private final Clock clock;
  private final MeterRegistry meters;
  private final String pod;
  private final boolean enabled;
  private final boolean eventsEnabled;
  private final boolean tasksEnabled;
  private final boolean stateEnabled;
  private final StateControl states;
  private final boolean streamsEnabled;
  private final StreamProperties streamProperties;
  private final boolean harnessEventsEnabled;
  private final VmManagerClient manager;
  private final boolean secretsEnabled;
  private final VmEventStore events;
  private final EventRateLimiter rateLimit;
  // One entry per live VM; Tomcat bounds all accepted sockets with max-connections.
  private final ConcurrentHashMap<UUID, Connection> connections = new ConcurrentHashMap<>();
  private final Object lifecycle = new Object();
  private volatile boolean running;

  public ControlSocketHandler(
      AgentService agents,
      ConnectionStore store,
      EnvelopeCodec codec,
      JsonMapper json,
      Clock clock,
      MeterRegistry meters,
      ControlProperties properties,
      FeatureProperties features,
      VmEventStore events,
      EventRateLimiter rateLimit,
      StateControl states,
      StreamProperties streamProperties,
      VmManagerClient manager) {
    this.agents = agents;
    this.store = store;
    this.codec = codec;
    this.json = json;
    this.clock = clock;
    this.meters = meters;
    this.pod = properties.pod().isBlank() ? "local" : properties.pod();
    this.enabled = features.controlV1();
    this.eventsEnabled = features.eventsV1();
    this.tasksEnabled = features.tasksV1();
    this.stateEnabled = features.stateV1();
    this.states = states;
    this.streamsEnabled = features.streamsV1();
    this.streamProperties = streamProperties;
    this.harnessEventsEnabled = features.harnessEventsV1();
    this.manager = manager;
    this.secretsEnabled = features.secretsV1();
    this.events = events;
    this.rateLimit = rateLimit;
    meters.gauge("agent.hub.control.connections", connections, Map::size);
    meters.gauge(
        "agent.hub.streams.active",
        connections,
        values ->
            values.values().stream()
                .mapToInt(
                    c -> {
                      var streams = c.streams.get();
                      return streams == null ? 0 : streams.active();
                    })
                .sum());
    meters.counter("agent.hub.control.connects", "outcome", "accepted");
    meters.counter("agent.hub.control.connects", "outcome", "refused");
  }

  @Override
  public boolean beforeHandshake(
      ServerHttpRequest request,
      ServerHttpResponse response,
      WebSocketHandler handler,
      Map<String, Object> attributes) {
    try {
      var servlet = ((ServletServerHttpRequest) request).getServletRequest();
      if (!running
          || servlet.getQueryString() != null
          || servlet.getContentLengthLong() > 0
          || servlet.getHeader("Transfer-Encoding") != null
          || servlet.getHeader("Sec-WebSocket-Protocol") != null)
        throw new IllegalArgumentException();
      var signature = servlet.getHeader("X-Agent-Signature-V2");
      // The control wire requires canonical padded base64 of exactly 64 signature bytes.
      if (signature == null || !signature.matches("[A-Za-z0-9_-]{26,64}:[A-Za-z0-9+/]{85}[AQgw]=="))
        throw new IllegalArgumentException();
      var identity =
          agents.connectControl(
              new SignedRequest(
                  servlet.getHeader("X-Agent-Vm"),
                  servlet.getHeader("X-Agent-Timestamp"),
                  signature,
                  servlet.getMethod(),
                  servlet.getRequestURI(),
                  new byte[0]));
      attributes.put(IDENTITY, identity);
      return true;
    } catch (RuntimeException e) {
      // Authentication and its durable nonce claim fail closed, including database outages.
      if (!(e instanceof IllegalArgumentException || e instanceof SignatureRefusedException)) {
        LOG.warn("Control handshake failed ({})", e.getClass().getSimpleName());
      }
      meters.counter("agent.hub.control.connects", "outcome", "refused").increment();
      response.setStatusCode(HttpStatus.UNAUTHORIZED);
      response.getHeaders().setContentType(MediaType.APPLICATION_PROBLEM_JSON);
      try {
        response
            .getBody()
            .write(
                json.writeValueAsBytes(
                    ProblemDetail.forStatusAndDetail(
                        HttpStatus.UNAUTHORIZED, "request signature refused")));
      } catch (IOException _) {
        /* The requester may already be gone. */
      }
      return false;
    }
  }

  @Override
  public void afterHandshake(
      ServerHttpRequest request,
      ServerHttpResponse response,
      WebSocketHandler handler,
      Exception exception) {}

  @Override
  public void afterConnectionEstablished(WebSocketSession session) throws Exception {
    session.setBinaryMessageSizeLimit(FrameCodec.MAX_MESSAGE);
    session.setTextMessageSizeLimit(FrameCodec.MAX_MESSAGE);
    if (session instanceof NativeWebSocketSession nativeSession
        && nativeSession.getNativeSession(Session.class) instanceof Session standard) {
      standard.setMaxIdleTimeout(0);
      standard.getUserProperties().put("org.apache.tomcat.websocket.BLOCKING_SEND_TIMEOUT", 1000L);
    }
    var identity = (Identity) session.getAttributes().get(IDENTITY);
    synchronized (lifecycle) {
      if (!running) {
        session.close(CloseStatus.GOING_AWAY);
        return;
      }
      var owner = store.claim(identity, pod);
      if (owner == null) {
        session.close(CloseStatus.POLICY_VIOLATION);
        return;
      }
      meters.counter("agent.hub.control.connects", "outcome", "accepted").increment();
      var connection = new Connection(session, identity, owner);
      session.getAttributes().put(CONNECTION, connection);
      var previous = connections.put(identity.vmId(), connection);
      if (previous != null) previous.close(1008);
    }
  }

  @Override
  protected void handleTextMessage(WebSocketSession session, TextMessage message) throws Exception {
    session.close(CloseStatus.PROTOCOL_ERROR);
  }

  @Override
  protected void handleBinaryMessage(WebSocketSession session, BinaryMessage message) {
    if (!(session.getAttributes().get(CONNECTION) instanceof Connection c)) return;
    synchronized (c) {
      String replyTo = null;
      String eventType = null;
      try {
        if (!running) return;
        if (!c.negotiated && System.nanoTime() - c.started >= Duration.ofSeconds(10).toNanos()) {
          c.close(1008);
          return;
        }
        if (c.partial.size() + message.getPayloadLength() > FrameCodec.MAX_MESSAGE)
          throw new ProtocolException(1009, "invalid_frame", null, true);
        var bytes = new byte[message.getPayloadLength()];
        message.getPayload().get(bytes);
        c.partial.writeBytes(bytes);
        if (!message.isLast()) return;
        if (!store.current(c.owner, c.identity)) {
          c.close(1008);
          return;
        }
        var frame = FrameCodec.decode(ByteBuffer.wrap(c.partial.toByteArray()));
        c.partial.reset();
        if (frame.type() != 0) {
          if (!c.negotiated) c.close(1008);
          else {
            var streams = c.streams.get();
            if (streams != null) streams.receive(frame);
            else c.rejectStream(frame.stream());
          }
          return;
        }
        var envelope = codec.decode(frame.payload());
        replyTo = envelope.id();
        count("in", envelope.type());
        if (EnvelopeCodec.EVENT_TYPES.contains(envelope.type())) eventType = envelope.type();
        if (!c.negotiated && !envelope.type().equals("hello")) {
          c.close(1008);
          return;
        }
        if (!EnvelopeCodec.TYPES.contains(envelope.type())) {
          c.error(envelope.id(), "unknown_type");
          return;
        }
        if (eventType != null) {
          if (!c.events
              || (eventType.equals("event.task.due") && !c.tasks)
              || (eventType.startsWith("event.harness.") && !c.harnessEvents)) {
            eventCount(eventType, "refused");
            c.error(envelope.id(), "capability_required");
            return;
          }
          codec.validate(envelope);
          long retry = rateLimit.retryAfterMs(c.identity.vmId());
          if (retry > 0) {
            eventCount(eventType, "rate_limited");
            c.send(
                "error",
                envelope.id(),
                Map.of(
                    "code",
                    "rate_limited",
                    "message",
                    "Event rate exceeded",
                    "retryAfterMs",
                    retry));
            return;
          }
          var outcome = events.accept(c.identity.vmId(), envelope);
          if (outcome == VmEventStore.Outcome.CONFLICT) {
            eventCount(eventType, "refused");
            c.error(envelope.id(), "id_conflict");
          } else {
            eventCount(eventType, outcome == VmEventStore.Outcome.STORED ? "stored" : "duplicate");
            // The store proxy has committed; no socket send is held inside its transaction.
            c.send("ack", envelope.id(), Map.of());
          }
          return;
        }
        if (envelope.type().equals("state.applied") && c.state) {
          codec.validate(envelope);
          states.applied(c.identity.vmId(), envelope.payload());
          c.send("ack", envelope.id(), Map.of());
          return;
        }
        if (c.secrets && List.of("ack", "error", "secrets.list.result").contains(envelope.type())) {
          codec.validate(envelope);
          c.secretReplies.accept(envelope);
          return;
        }
        // Future capabilities are refused without interpreting their payloads.
        if (!List.of("hello", "heartbeat", "ack", "error").contains(envelope.type())) {
          c.error(envelope.id(), "capability_required");
          return;
        }
        codec.validate(envelope);
        switch (envelope.type()) {
          case "hello" -> {
            if (c.negotiated) {
              c.error(envelope.id(), "invalid_payload");
              return;
            }
            var capabilities = new ArrayList<String>();
            envelope.payload().path("capabilities").forEach(n -> capabilities.add(n.asText()));
            if (!capabilities.contains("control.v1")) {
              c.close(1008);
              return;
            }
            c.control = enabled;
            c.events = enabled && eventsEnabled && capabilities.contains("events.v1");
            c.harnessEvents =
                c.events && harnessEventsEnabled && capabilities.contains("harness-events.v1");
            c.tasks = c.events && tasksEnabled && capabilities.contains("tasks.v1");
            var desired =
                stateEnabled && enabled
                    ? states.observe(
                        c.identity.vmId(),
                        envelope.payload(),
                        true,
                        capabilities.contains("state.v1"))
                    : null;
            c.state = capabilities.contains("state.v1") && desired != null && desired.isObject();
            c.secrets = c.state && secretsEnabled && capabilities.contains("secrets.v1");
            if (c.control && streamsEnabled && capabilities.contains("streams.v1")) {
              c.streams.set(new StreamConnection(json, meters, streamProperties, c::sendFrame));
            }
            var selected = new ArrayList<String>();
            if (c.control) selected.add("control.v1");
            if (c.events) selected.add("events.v1");
            if (c.tasks) selected.add("tasks.v1");
            if (c.state) selected.add("state.v1");
            if (c.streams.get() != null) selected.add("streams.v1");
            if (c.harnessEvents) selected.add("harness-events.v1");
            if (c.secrets) selected.add("secrets.v1");
            if (!store.hello(
                c.owner, envelope.payload().path("supervisorVersion").asText(), selected)) {
              c.close(1008);
              return;
            }
            if (!store.harnessEvents(c.owner, c.harnessEvents)) {
              c.close(1008);
              return;
            }
            if (c.secrets) manager.rememberSecretCapability(c.identity.vmId());
            c.negotiated = true;
            c.send(
                "welcome",
                envelope.id(),
                Map.of(
                    "serverTime",
                    clock.instant().toString(),
                    "heartbeatSeconds",
                    30,
                    "features",
                    selected));
            if (c.state) c.send("state.desired", null, desired);
            if (!enabled) c.close(1000);
          }
          case "heartbeat" -> {
            if (!c.control) {
              c.error(envelope.id(), "capability_required");
              return;
            }
            var heartbeat =
                agents.heartbeat(c.identity.vmId(), json.writeValueAsBytes(envelope.payload()));
            var payload = new HashMap<String, Object>();
            payload.put("status", heartbeat.status());
            payload.put("firewall", heartbeat.firewall());
            if (c.state) {
              var desired = states.observe(c.identity.vmId(), envelope.payload(), false, true);
              if (desired != null && desired.isObject()) c.send("state.desired", null, desired);
            } else c.send("heartbeat.result", envelope.id(), payload);
          }
          default -> {
            /* No ack/error reply loops. */
          }
        }
      } catch (ProtocolException e) {
        if (eventType != null) eventCount(eventType, "refused");
        if (!e.silent()) c.error(e.replyTo(), e.code());
        if (e.closeCode() != 0) c.close(e.closeCode());
      } catch (VmNotFoundException _) {
        c.close(1008);
      } catch (RuntimeException e) {
        if (eventType != null) eventCount(eventType, "refused");
        LOG.warn(
            "Control message failed for VM {} ({})",
            c.identity.vmId(),
            e.getClass().getSimpleName());
        c.error(replyTo, "unavailable");
      }
    }
  }

  boolean hasLocalConnection(UUID vmId) {
    var c = connections.get(vmId);
    return c != null
        && running
        && c.negotiated
        && c.session.isOpen()
        && store.current(c.owner, c.identity);
  }

  JsonNode secret(UUID vmId, EnvelopeCodec.Message message) {
    var c = connections.get(vmId);
    if (!hasLocalConnection(vmId) || c == null)
      throw new MessageException(HttpStatus.NOT_FOUND, "the VM has no control connection");
    var id = Ulids.next(clock.instant());
    CompletableFuture<JsonNode> reply;
    synchronized (c) {
      if (!c.secrets)
        throw new MessageException(
            HttpStatus.CONFLICT, "start the workspace first; secrets.v1 is not connected");
      reply = c.secretReplies.register(id, message.type());
      try {
        c.session.sendMessage(
            new BinaryMessage(
                codec.encode(id, message.type(), null, message.payload(), clock.instant())));
        count("out", message.type());
      } catch (IOException | RuntimeException _) {
        c.secretReplies.remove(id);
        throw new MessageException(
            HttpStatus.BAD_GATEWAY, "secret delivery failed; retry the operation");
      }
    }
    try {
      return SecretReplies.await(reply);
    } finally {
      c.secretReplies.remove(id);
    }
  }

  private void eventCount(String type, String outcome) {
    meters.counter("agent.hub.events", "type", type, "outcome", outcome).increment();
  }

  /** A negotiated local connection; stream calls never authenticate or touch last-seen again. */
  public StreamConnection streams(UUID vmId) {
    var connection = connections.get(vmId);
    return running && connection != null && connection.negotiated ? connection.streams.get() : null;
  }

  public boolean localPod(String ownerPod) {
    return pod.equals(ownerPod);
  }

  enum Delivery {
    SENT,
    NO_CONNECTION,
    CAPABILITY_REQUIRED,
    UNAVAILABLE
  }

  boolean local(ConnectionStore.Owner owner) {
    return pod.equals(owner.pod());
  }

  Delivery send(UUID vmId, EnvelopeCodec.Message message) {
    var c = connections.get(vmId);
    if (c == null || !running || !c.negotiated || !store.current(c.owner, c.identity))
      return Delivery.NO_CONNECTION;
    synchronized (c) {
      if (!c.session.isOpen()) return Delivery.NO_CONNECTION;
      if (message.type().equals("state.desired") ? !c.state : !c.events)
        return Delivery.CAPABILITY_REQUIRED;
      return c.send(message.type(), null, message.payload()) ? Delivery.SENT : Delivery.UNAVAILABLE;
    }
  }

  @Override
  public void handleTransportError(WebSocketSession session, Throwable exception) throws Exception {
    LOG.debug("Control transport failed ({})", exception.getClass().getSimpleName());
    session.close(CloseStatus.SERVER_ERROR);
  }

  @Override
  public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
    if (session.getAttributes().get(CONNECTION) instanceof Connection c) {
      c.secretReplies.close();
      connections.remove(c.identity.vmId(), c);
      var streams = c.streams.get();
      if (streams != null) streams.disconnected();
      try {
        store.remove(c.owner);
      } finally {
        meters
            .timer("agent.hub.control.connection.age")
            .record(Duration.ofNanos(System.nanoTime() - c.started));
        synchronized (lifecycle) {
          lifecycle.notifyAll();
        }
      }
    }
  }

  @Override
  public boolean supportsPartialMessages() {
    return true;
  }

  /** Also observes revocations/re-enrollments and replacements made through either replica. */
  @Scheduled(fixedDelay = 1000)
  public void reconcile() {
    if (connections.isEmpty() || !running) return;
    try {
      var snapshot = List.copyOf(connections.values());
      var live = store.live(pod);
      snapshot.forEach(
          c -> {
            var owned = live.get(c.identity.vmId());
            if ((!c.negotiated && System.nanoTime() - c.started >= Duration.ofSeconds(10).toNanos())
                || owned == null
                || !owned.owner().equals(c.owner)
                || !Arrays.equals(owned.publicKey(), c.identity.publicKey())) c.close(1008);
          });
    } catch (RuntimeException e) {
      LOG.warn("Control ownership sweep failed on pod {} ({})", pod, e.getClass().getSimpleName());
      connections.forEach((_, c) -> c.close(1011));
    }
  }

  private void count(String direction, String type) {
    meters
        .counter(
            "agent.hub.control.messages",
            "direction",
            direction,
            "type",
            EnvelopeCodec.TYPES.contains(type) ? type : "other")
        .increment();
  }

  @Override
  public void start() {
    running = true;
  }

  @Override
  public boolean isRunning() {
    return running;
  }

  // Before the web server stops and while PostgreSQL is still available.
  @Override
  public int getPhase() {
    return Integer.MAX_VALUE;
  }

  @Override
  public void stop(Runnable callback) {
    Thread.ofVirtual()
        .name("control-drain")
        .start(
            () -> {
              try {
                stop();
              } finally {
                callback.run();
              }
            });
  }

  @Override
  public void stop() {
    synchronized (lifecycle) {
      if (!running) return;
      running = false;
    }
    long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
    // A slow socket must not delay notifying the other VMs or extend the drain deadline.
    connections.forEach(
        (_, c) ->
            Thread.ofVirtual()
                .name("control-reconnect")
                .start(
                    () ->
                        c.send(
                            "reconnect",
                            null,
                            Map.of("afterMs", ThreadLocalRandom.current().nextInt(1000, 5001)))));
    synchronized (lifecycle) {
      while (!connections.isEmpty() && System.nanoTime() < deadline) {
        try {
          lifecycle.wait(Math.max(1, (deadline - System.nanoTime()) / 1000000));
        } catch (InterruptedException _) {
          Thread.currentThread().interrupt();
          break;
        }
      }
    }
    var closing =
        connections.values().stream()
            .map(
                c ->
                    CompletableFuture.runAsync(
                        () -> c.close(1001),
                        task -> Thread.ofVirtual().name("control-close").start(task)))
            .toArray(CompletableFuture[]::new);
    try {
      CompletableFuture.allOf(closing).get(2, TimeUnit.SECONDS);
    } catch (InterruptedException _) {
      Thread.currentThread().interrupt();
    } catch (ExecutionException | TimeoutException e) {
      // All closes were requested; transport sends have a one-second timeout.
      LOG.warn(
          "Control drain could not finish all socket closes ({})", e.getClass().getSimpleName());
    }
    store.removePod(pod);
  }

  private final class Connection {
    final WebSocketSession session;
    final Identity identity;
    final ConnectionStore.Owner owner;
    final ByteArrayOutputStream partial = new ByteArrayOutputStream();
    final long started = System.nanoTime();
    volatile boolean negotiated;
    boolean control;
    boolean events;
    boolean tasks;
    boolean state;
    final AtomicReference<StreamConnection> streams = new AtomicReference<>();
    boolean harnessEvents;
    boolean secrets;
    final SecretReplies secretReplies = new SecretReplies();

    Connection(WebSocketSession session, Identity identity, ConnectionStore.Owner owner) {
      this.session = session;
      this.identity = identity;
      this.owner = owner;
    }

    synchronized boolean send(String type, String re, Object payload) {
      if (!session.isOpen()) return false;
      try {
        var encoded = codec.encode(type, re, payload, clock.instant());
        var streams = this.streams.get();
        if (streams == null) session.sendMessage(new BinaryMessage(encoded));
        else streams.control(FrameCodec.decode(encoded));
        count("out", type);
        return true;
      } catch (IOException | RuntimeException e) {
        LOG.debug(
            "Control send failed for VM {} ({})", identity.vmId(), e.getClass().getSimpleName());
        close(1011);
        return false;
      }
    }

    void error(String re, String code) {
      if (re == null) {
        close(1011);
        return;
      }
      send("error", re, Map.of("code", code, "message", "Control message refused"));
    }

    synchronized void rejectStream(long stream) {
      try {
        session.sendMessage(
            new BinaryMessage(
                FrameCodec.encode(
                    new FrameCodec.Frame(
                        3,
                        stream,
                        json.writeValueAsBytes(
                            Map.of("code", 3, "reason", "Streams are not negotiated"))))));
        count("out", "other");
      } catch (IOException | RuntimeException e) {
        LOG.debug(
            "Control send failed for VM {} ({})", identity.vmId(), e.getClass().getSimpleName());
        close(1011);
      }
    }

    void sendFrame(FrameCodec.Frame frame) {
      if (!session.isOpen()) throw new IllegalStateException("control connection closed");
      try {
        session.sendMessage(new BinaryMessage(FrameCodec.encode(frame)));
      } catch (IOException e) {
        close(1011);
        throw new IllegalStateException("control send failed", e);
      }
    }

    void close(int code) {
      var streams = this.streams.get();
      if (streams != null) streams.disconnected();
      try {
        session.close(new CloseStatus(code));
      } catch (IOException _) {
        /* Transport already gone. */
      }
    }
  }
}
