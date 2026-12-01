package io.github.kalpak44.workspacedai.agenthub.control;

import static org.assertj.core.api.Assertions.*;

import io.github.kalpak44.workspacedai.agenthub.TestCallers;
import io.github.kalpak44.workspacedai.agenthub.TestDatabase;
import io.github.kalpak44.workspacedai.agenthub.agent.AgentService.Identity;
import io.github.kalpak44.workspacedai.agenthub.agent.EnrollmentService;
import io.github.kalpak44.workspacedai.agenthub.vmmanager.FakeVmManager;
import io.micrometer.core.instrument.MeterRegistry;
import java.net.URI;
import java.net.http.WebSocketHandshakeException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.Signature;
import java.security.spec.PKCS8EncodedKeySpec;
import java.sql.Array;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {
      "workspaced.features.control-v1=true",
      "workspaced.features.tasks-v1=true",
      "workspaced.agent-hub.peers.self=127.0.0.7"
    })
@Import({TestDatabase.class, TestCallers.class, ControlRoutesTest.FixedTime.class})
class ControlRoutesTest {
  static final FakeVmManager VM_MANAGER = new FakeVmManager();
  static final JsonNode HANDSHAKE = ProtocolVectors.ALL.path("handshake");
  static final Instant NOW =
      Instant.ofEpochSecond(Long.parseLong(HANDSHAKE.path("timestamp").asText()));
  static final String ORIGINAL_ID = "01KBDYKGM00000000000000001";
  @LocalServerPort int port;
  @Autowired EnrollmentService enrollments;
  @Autowired ConnectionStore store;
  @Autowired ConnectionRepository connections;
  @Autowired ControlSocketHandler control;
  @Autowired JdbcTemplate jdbc;
  @Autowired MeterRegistry meters;
  final EnvelopeCodec codec = new EnvelopeCodec();

  @TestConfiguration(proxyBeanMethods = false)
  static class FixedTime {
    @Bean
    @Primary
    Clock vectorClock() {
      return Clock.fixed(NOW, ZoneOffset.UTC);
    }
  }

  @DynamicPropertySource
  static void properties(DynamicPropertyRegistry registry) {
    registry.add("workspaced.agent-hub.vm-manager-url", () -> VM_MANAGER.url().toString());
  }

  @AfterAll
  static void closeManager() {
    VM_MANAGER.close();
  }

  @Test
  void eventsAndStreamsFlagsDefaultOffEvenWhenAnnounced() throws Exception {
    var vm = UUID.randomUUID();
    enroll(vm);
    try (var client = connect(vm)) {
      client.send(
          codec.encode(
              "hello",
              null,
              Map.of(
                  "supervisorVersion",
                  "test",
                  "capabilities",
                  List.of("control.v1", "events.v1", "tasks.v1", "state.v1", "streams.v1"),
                  "observedRevision",
                  0,
                  "bootId",
                  UUID.randomUUID().toString()),
              NOW));
      assertThat(client.envelope().path("payload").path("features"))
          .isEqualTo(ProtocolVectors.JSON.readTree("[\"control.v1\"]"));
      assertThat(control.streams(vm)).isNull();
      client.send(codec.encode("event.files.changed", null, Map.of("area", "tasks"), NOW));
      assertThat(client.envelope().path("payload").path("code").asText())
          .isEqualTo("capability_required");
    }
  }

  @Test
  void exactGoldenHandshakeHelloAndHeartbeatReachTheRealHubAndDatabase() throws Exception {
    var vm = UUID.fromString(HANDSHAKE.path("vmId").asText());
    enroll(vm);
    var headers = new HashMap<String, String>();
    HANDSHAKE
        .path("headers")
        .properties()
        .forEach(e -> headers.put(e.getKey(), e.getValue().asText()));
    assertThat(sign(HANDSHAKE.path("canonical").asText()))
        .isEqualTo(HANDSHAKE.path("signatureBase64").asText());
    try (var client = ControlClient.open(uri(), headers).get(5, TimeUnit.SECONDS)) {
      var goldenHello =
          HexFormat.of().parseHex(ProtocolVectors.ALL.path("frames").get(0).path("hex").asText());
      // Fragmentation is reassembled before parsing the protocol header or JSON.
      client.socket.sendBinary(ByteBuffer.wrap(goldenHello, 0, 3), false).join();
      client
          .socket
          .sendBinary(ByteBuffer.wrap(goldenHello, 3, goldenHello.length - 3), true)
          .join();
      var welcome = client.envelope();
      assertThat(welcome.path("type").asText()).isEqualTo("welcome");
      assertThat(welcome.path("re").asText()).isEqualTo(ORIGINAL_ID);
      assertThat(welcome.path("payload").path("features"))
          .isEqualTo(ProtocolVectors.JSON.readTree("[\"control.v1\"]"));
      assertThat(welcome.path("payload").path("serverTime").asText()).isEqualTo(NOW.toString());
      assertThat(welcome.path("payload").path("heartbeatSeconds").asInt()).isEqualTo(30);
      var row = jdbc.queryForMap("select * from vm_connection where vm_id = ?", vm);
      assertThat(row.get("pod")).isEqualTo("127.0.0.7");
      assertThat(row.get("supervisor_version")).isEqualTo("test-1");
      assertThat((String[]) ((Array) row.get("capabilities")).getArray())
          .containsExactly("control.v1");
      VM_MANAGER.vmStatus = "RESTARTING";
      VM_MANAGER.firewall = "[{\"protocol\":\"tcp\",\"port\":\"443\",\"sourceIps\":[]}]";
      try {
        client.send(
            ByteBuffer.wrap(
                HexFormat.of()
                    .parseHex(ProtocolVectors.ALL.path("frames").get(1).path("hex").asText())));
        var result = client.envelope();
        assertThat(result.path("type").asText()).isEqualTo("heartbeat.result");
        assertThat(result.path("re").asText())
            .isEqualTo(
                ProtocolVectors.ALL
                    .path("frames")
                    .get(1)
                    .path("decoded")
                    .path("envelope")
                    .path("id")
                    .asText());
        assertThat(result.path("payload").path("status").asText()).isEqualTo("RESTARTING");
        assertThat(result.path("payload").path("firewall"))
            .isEqualTo(ProtocolVectors.JSON.readTree(VM_MANAGER.firewall));
        assertThat(VM_MANAGER.reports).contains("heartbeat " + vm);
        assertThat(VM_MANAGER.bodies.stream().map(ProtocolVectors.JSON::readTree))
            .anySatisfy(
                body ->
                    assertThat(body.path("memory").path("availableBytes").asInt()).isEqualTo(512));
      } finally {
        VM_MANAGER.vmStatus = "READY";
        VM_MANAGER.firewall = null;
      }
      assertThat(
              jdbc.queryForObject(
                      "select last_seen_at from agent where vm_id = ?", Timestamp.class, vm)
                  .toInstant())
          .isEqualTo(NOW);
      assertThat(meters.get("agent.hub.control.connections").gauge().value())
          .isGreaterThanOrEqualTo(1);
      assertThat(
              meters.get("agent.hub.control.connects").tag("outcome", "accepted").counter().count())
          .isGreaterThanOrEqualTo(1);
      client.socket.sendPing(ByteBuffer.wrap(new byte[] {1, 2, 3})).join();
      assertThat(client.next()).isEqualTo(ByteBuffer.wrap(new byte[] {1, 2, 3}));
      assertThatThrownBy(() -> ControlClient.open(uri(), headers).join())
          .hasCauseInstanceOf(WebSocketHandshakeException.class);
    }
    awaitRemoved(vm);
  }

  @Test
  void authenticatedReplacementClosesTheOldConnectionAndItsCleanupPreservesTheNewRow()
      throws Exception {
    var vm = UUID.randomUUID();
    enroll(vm);
    var first = connect(vm);
    hello(first);
    try (var second = connect(vm)) {
      assertThat(first.next()).isEqualTo(new ControlClient.Closed(1008));
      hello(second);
      control.reconcile();
      assertThat(
              jdbc.queryForObject(
                  "select count(*) from vm_connection where vm_id = ?", Integer.class, vm))
          .isEqualTo(1);
      second.send(codec.encode("heartbeat", null, heartbeatPayload(), NOW));
      assertThat(second.envelope().path("type").asText()).isEqualTo("heartbeat.result");
    }
    awaitRemoved(vm);
  }

  @Test
  void claimsResetHelloAndFenceEveryStaleMutation() {
    var vm = UUID.randomUUID();
    var key = HexFormat.of().parseHex(HANDSHAKE.path("publicKeyHex").asText());
    var identity = new Identity(vm, key);
    assertThat(store.claim(identity, "store-test")).isNull();
    enroll(vm);
    assertThat(store.claim(new Identity(vm, new byte[32]), "store-test")).isNull();
    var first = store.claim(identity, "store-test");
    try {
      assertThat(store.hello(first, "first", List.of("control.v1", "future.v1"))).isTrue();
      var row = connections.findById(vm).orElseThrow();
      assertThat(row.getVmId()).isEqualTo(vm);
      assertThat(row.getPod()).isEqualTo("store-test");
      assertThat(row.getConnectedAt()).isEqualTo(first.connectedAt());
      assertThat(row.getSupervisorVersion()).isEqualTo("first");
      assertThat(row.getCapabilities()).containsExactly("control.v1", "future.v1");
      var second = store.claim(identity, "store-test");
      assertThat(second.connectedAt()).isAfter(first.connectedAt());
      row = connections.findById(vm).orElseThrow();
      assertThat(row.getSupervisorVersion()).isNull();
      assertThat(row.getCapabilities()).isEmpty();
      assertThat(store.hello(first, "stale", List.of("stale"))).isFalse();
      store.remove(first);
      assertThat(store.current(first, identity)).isFalse();
      assertThat(store.current(second, new Identity(vm, new byte[32]))).isFalse();
      assertThat(store.current(second, identity)).isTrue();
      assertThat(store.live("store-test").get(vm).owner()).isEqualTo(second);
      assertThat(store.live("store-test").get(vm).publicKey()).containsExactly(key);
      assertThat(store.live("other-store-test")).doesNotContainKey(vm);
    } finally {
      store.removePod("store-test");
    }
    assertThat(connections.existsById(vm)).isFalse();
  }

  @Test
  void concurrentClaimsSerializeAndOnlyTheNewestOwnerCanRemoveTheRow() throws Exception {
    var vm = UUID.randomUUID();
    enroll(vm);
    var identity =
        new Identity(vm, HexFormat.of().parseHex(HANDSHAKE.path("publicKeyHex").asText()));
    var first = CompletableFuture.supplyAsync(() -> store.claim(identity, "claim-first"));
    var second = CompletableFuture.supplyAsync(() -> store.claim(identity, "claim-second"));
    var a = first.get(5, TimeUnit.SECONDS);
    var b = second.get(5, TimeUnit.SECONDS);
    var newest = a.connectedAt().isAfter(b.connectedAt()) ? a : b;
    var stale = newest.equals(a) ? b : a;
    assertThat(newest.connectedAt()).isAfter(stale.connectedAt());
    try {
      store.remove(stale);
      assertThat(store.current(newest, identity)).isTrue();
    } finally {
      store.remove(newest);
    }
    assertThat(connections.existsById(vm)).isFalse();
  }

  @Test
  void otherPodReplacementAndStaleCleanupAreFenced() throws Exception {
    var vm = UUID.randomUUID();
    enroll(vm);
    try (var client = connect(vm)) {
      hello(client);
      var identity =
          new Identity(vm, HexFormat.of().parseHex(HANDSHAKE.path("publicKeyHex").asText()));
      var replacement = store.claim(identity, "127.0.0.8");
      control.reconcile();
      assertThat(client.next()).isEqualTo(new ControlClient.Closed(1008));
      assertThat(store.current(replacement, identity)).isTrue();
      store.remove(replacement);
    }
  }

  @Test
  void deletionAndKeyReplacementRevokeConnectionsAcrossPods() throws Exception {
    for (boolean sameKey : new boolean[] {false, true}) {
      var vm = UUID.randomUUID();
      enroll(vm);
      try (var client = connect(vm)) {
        hello(client);
        enrollments.revoke(vm);
        if (sameKey) enroll(vm);
        assertThat(client.next()).isEqualTo(new ControlClient.Closed(1008));
      }
      awaitRemoved(vm);
    }
    var vm = UUID.randomUUID();
    enroll(vm);
    try (var client = connect(vm)) {
      hello(client);
      var bytes = new byte[32];
      bytes[0] = 1;
      jdbc.update("update agent set public_key = ? where vm_id = ?", bytes, vm);
      assertThat(client.next()).isEqualTo(new ControlClient.Closed(1008));
    }
  }

  @Test
  void unknownTypesAreCorrelatedAndHaveBoundedMetricLabels() throws Exception {
    var vm = UUID.randomUUID();
    enroll(vm);
    try (var client = connect(vm)) {
      hello(client);
      client.send(codec.encode("unbounded-user-type-" + UUID.randomUUID(), null, Map.of(), NOW));
      var error = client.envelope();
      assertThat(error.path("type").asText()).isEqualTo("error");
      assertThat(error.path("re").asText()).matches("[0-7][0-9A-HJKMNP-TV-Z]{25}");
      assertThat(error.path("payload").path("code").asText()).isEqualTo("unknown_type");
      assertThat(
              meters
                  .get("agent.hub.control.messages")
                  .tag("direction", "in")
                  .tag("type", "other")
                  .counter()
                  .count())
          .isGreaterThanOrEqualTo(1);
      client.send(
          codec.encode("state.applied", ORIGINAL_ID, Map.of("revision", 1, "result", "ok"), NOW));
      assertThat(client.envelope().path("payload").path("code").asText())
          .isEqualTo("capability_required");
      client.send(codec.encode("ack", ORIGINAL_ID, Map.of(), NOW));
      client.send(codec.encode("heartbeat", null, heartbeatPayload(), NOW));
      assertThat(client.envelope().path("type").asText()).isEqualTo("heartbeat.result");
    }
  }

  @Test
  void malformedFramingAndEnvelopeErrorsHaveTheSpecifiedTransportBehavior() throws Exception {
    for (byte[] bytes :
        new byte[][] {new byte[4], new byte[] {5, 0, 0, 0, 0}, new byte[] {0, 0, 0, 0, 2}}) {
      var vm = UUID.randomUUID();
      enroll(vm);
      try (var client = connect(vm)) {
        client.send(ByteBuffer.wrap(bytes));
        assertThat(client.next()).isEqualTo(new ControlClient.Closed(1002));
      }
    }
    for (String invalid : new String[] {"{", "[]", "{}", "{\"id\":\"invalid\"}"}) {
      var vm = UUID.randomUUID();
      enroll(vm);
      try (var client = connect(vm)) {
        client.send(
            FrameCodec.encode(
                new FrameCodec.Frame(0, 0, invalid.getBytes(StandardCharsets.UTF_8))));
        assertThat(client.next()).isEqualTo(new ControlClient.Closed(1007));
      }
    }
    var vm = UUID.randomUUID();
    enroll(vm);
    try (var client = connect(vm)) {
      var hello = helloEnvelope();
      hello.put("v", 2);
      client.send(
          FrameCodec.encode(
              new FrameCodec.Frame(0, 0, ProtocolVectors.JSON.writeValueAsBytes(hello))));
      assertThat(client.envelope().path("payload").path("code").asText())
          .isEqualTo("unsupported_version");
      assertThat(client.next()).isEqualTo(new ControlClient.Closed(1002));
    }
  }

  @Test
  void negotiationMustPrecedeApplicationTrafficAndHasADeadline() throws Exception {
    var vm = UUID.randomUUID();
    enroll(vm);
    try (var client = connect(vm)) {
      client.send(codec.encode("heartbeat", null, heartbeatPayload(), NOW));
      assertThat(client.next()).isEqualTo(new ControlClient.Closed(1008));
    }
    vm = UUID.randomUUID();
    enroll(vm);
    try (var client = connect(vm)) {
      assertThat(client.socket.isOutputClosed()).isFalse();
      Awaitility.await().atMost(Duration.ofSeconds(13)).until(() -> client.socket.isInputClosed());
      assertThat(client.next()).isEqualTo(new ControlClient.Closed(1008));
    }
  }

  @Test
  void textAndOversizedMessagesAreClosedWithoutParsingThem() throws Exception {
    var vm = UUID.randomUUID();
    enroll(vm);
    try (var client = connect(vm)) {
      client.socket.sendText("{}", true).join();
      assertThat(client.next()).isEqualTo(new ControlClient.Closed(1002));
    }
    vm = UUID.randomUUID();
    enroll(vm);
    try (var client = connect(vm)) {
      var oversized = new byte[FrameCodec.MAX_MESSAGE];
      client.socket.sendBinary(ByteBuffer.wrap(oversized), false).join();
      client.socket.sendBinary(ByteBuffer.wrap(new byte[] {0}), true).join();
      assertThat(client.next()).isEqualTo(new ControlClient.Closed(1009));
    }
  }

  @Test
  void transientManagerFailureIsCorrelatedAndDeletionClosesTheConnection() throws Exception {
    var vm = UUID.randomUUID();
    enroll(vm);
    try (var client = connect(vm)) {
      hello(client);
      VM_MANAGER.status = 503;
      try {
        client.send(codec.encode("heartbeat", null, heartbeatPayload(), NOW));
        assertThat(client.envelope().path("payload").path("code").asText())
            .isEqualTo("unavailable");
      } finally {
        VM_MANAGER.status = 0;
      }
      VM_MANAGER.gone.add(vm);
      try {
        client.send(codec.encode("heartbeat", null, heartbeatPayload(), NOW));
        assertThat(client.next()).isEqualTo(new ControlClient.Closed(1008));
      } finally {
        VM_MANAGER.gone.remove(vm);
      }
    }
  }

  @Test
  void shutdownSendsJitteredReconnectAndWaitsForClientsBeforeRemovingPodRows() throws Exception {
    var vm = UUID.randomUUID();
    enroll(vm);
    var client = connect(vm);
    hello(client);
    var draining = CompletableFuture.runAsync(control::stop);
    try {
      var hint = client.envelope();
      assertThat(hint.path("type").asText()).isEqualTo("reconnect");
      assertThat(hint.path("re").isNull()).isTrue();
      assertThat(hint.path("payload").path("afterMs").asInt()).isBetween(1000, 5000);
      assertThat(draining).isNotDone();
      client.close();
      draining.get(5, TimeUnit.SECONDS);
      awaitRemoved(vm);
      assertThat(control.isRunning()).isFalse();
      assertThatThrownBy(() -> connect(vm)).hasCauseInstanceOf(WebSocketHandshakeException.class);
    } finally {
      control.start();
    }
  }

  @Test
  void shutdownClosesUnresponsiveClientsWith1001AfterThirtySeconds() throws Exception {
    var vm = UUID.randomUUID();
    enroll(vm);
    var client = connect(vm);
    hello(client);
    long started = System.nanoTime();
    var draining = CompletableFuture.runAsync(control::stop);
    try {
      assertThat(client.envelope().path("type").asText()).isEqualTo("reconnect");
      draining.get(33, TimeUnit.SECONDS);
      assertThat(Duration.ofNanos(System.nanoTime() - started))
          .isBetween(Duration.ofSeconds(29), Duration.ofSeconds(33));
      assertThat(client.next()).isEqualTo(new ControlClient.Closed(1001));
      awaitRemoved(vm);
    } finally {
      client.close();
      control.start();
    }
  }

  @Test
  void handshakeRequiresV2AndRejectsTamperingQueriesAndSubprotocols() throws Exception {
    var vm = UUID.randomUUID();
    enroll(vm);
    var missing = new HashMap<>(headers(vm));
    missing.put("X-Agent-Signature", missing.remove("X-Agent-Signature-V2"));
    var tampered = new HashMap<>(headers(vm));
    tampered.put("X-Agent-Timestamp", Long.toString(NOW.getEpochSecond() + 1));
    var unpadded = new HashMap<>(headers(vm));
    unpadded.computeIfPresent(
        "X-Agent-Signature-V2", (_, value) -> value.substring(0, value.length() - 2));
    var stale = new HashMap<>(headers(vm));
    stale.put("X-Agent-Timestamp", Long.toString(NOW.getEpochSecond() - 61));
    for (var invalid : List.of(Map.<String, String>of(), missing, tampered, unpadded, stale)) {
      assertThatThrownBy(() -> ControlClient.open(uri(), invalid).get(5, TimeUnit.SECONDS))
          .hasCauseInstanceOf(WebSocketHandshakeException.class)
          .satisfies(
              e ->
                  assertThat(
                          ((WebSocketHandshakeException) e.getCause()).getResponse().statusCode())
                      .isEqualTo(401));
    }
    var signed = headers(vm);
    assertThatThrownBy(
            () -> ControlClient.open(uri(), signed, "control.v1").get(5, TimeUnit.SECONDS))
        .hasCauseInstanceOf(WebSocketHandshakeException.class);
    assertThatThrownBy(
            () ->
                ControlClient.open(URI.create(uri() + "?not=permitted"), signed)
                    .get(5, TimeUnit.SECONDS))
        .hasCauseInstanceOf(WebSocketHandshakeException.class);
  }

  @Test
  void invalidPayloadsAreCorrelatedWhileAckAndErrorFailuresDoNotLoop() throws Exception {
    var vm = UUID.randomUUID();
    enroll(vm);
    try (var client = connect(vm)) {
      hello(client);
      var missing = helloEnvelope();
      missing.put("type", "heartbeat");
      missing.set("payload", ProtocolVectors.JSON.createObjectNode());
      client.send(
          FrameCodec.encode(
              new FrameCodec.Frame(0, 0, ProtocolVectors.JSON.writeValueAsBytes(missing))));
      var error = client.envelope();
      assertThat(error.path("re").asText()).isEqualTo(ORIGINAL_ID);
      assertThat(error.path("payload").path("code").asText()).isEqualTo("invalid_payload");
      missing.put("type", "error");
      client.send(
          FrameCodec.encode(
              new FrameCodec.Frame(0, 0, ProtocolVectors.JSON.writeValueAsBytes(missing))));
      missing.put("type", "ack");
      missing.remove("ts");
      client.send(
          FrameCodec.encode(
              new FrameCodec.Frame(0, 0, ProtocolVectors.JSON.writeValueAsBytes(missing))));
      client.send(codec.encode("heartbeat", null, heartbeatPayload(), NOW));
      assertThat(client.envelope().path("type").asText()).isEqualTo("heartbeat.result");
      client.send(FrameCodec.encode(new FrameCodec.Frame(2, 2, new byte[] {1})));
      var streamError = FrameCodec.decode(ByteBuffer.wrap((byte[]) client.next()));
      assertThat(streamError.type()).isEqualTo(3);
      assertThat(ProtocolVectors.JSON.readTree(streamError.payload()).path("code").asInt())
          .isEqualTo(3);
    }
  }

  private void enroll(UUID vm) {
    enrollments.enroll(
        vm, enrollments.issue(vm).token(), HANDSHAKE.path("publicKeyBase64").asText());
  }

  private ControlClient connect(UUID vm) throws Exception {
    return ControlClient.open(uri(), headers(vm)).get(5, TimeUnit.SECONDS);
  }

  private Map<String, String> headers(UUID vm) throws Exception {
    var nonce = UUID.randomUUID().toString();
    var canonical =
        "GET\n/api/v1/agent/connect\n"
            + HANDSHAKE.path("timestamp").asText()
            + "\n"
            + HANDSHAKE.path("bodySha256").asText()
            + "\n"
            + nonce;
    return Map.of(
        "X-Agent-Vm",
        vm.toString(),
        "X-Agent-Timestamp",
        HANDSHAKE.path("timestamp").asText(),
        "X-Agent-Signature-V2",
        nonce + ":" + sign(canonical));
  }

  static String sign(String canonical) throws Exception {
    var keyHex = "302e020100300506032b657004220420" + HANDSHAKE.path("privateSeedHex").asText();
    var key =
        KeyFactory.getInstance("Ed25519")
            .generatePrivate(new PKCS8EncodedKeySpec(HexFormat.of().parseHex(keyHex)));
    var signer = Signature.getInstance("Ed25519");
    signer.initSign(key);
    signer.update(canonical.getBytes(StandardCharsets.UTF_8));
    return Base64.getEncoder().encodeToString(signer.sign());
  }

  private void hello(ControlClient client) throws Exception {
    client.send(
        FrameCodec.encode(
            new FrameCodec.Frame(0, 0, ProtocolVectors.JSON.writeValueAsBytes(helloEnvelope()))));
    assertThat(client.envelope().path("type").asText()).isEqualTo("welcome");
  }

  private ObjectNode helloEnvelope() {
    return (ObjectNode)
        ProtocolVectors.ALL.path("frames").get(0).path("decoded").path("envelope").deepCopy();
  }

  private JsonNode heartbeatPayload() {
    return ProtocolVectors.ALL
        .path("frames")
        .get(1)
        .path("decoded")
        .path("envelope")
        .path("payload");
  }

  private URI uri() {
    return URI.create("ws://localhost:" + port + "/api/v1/agent/connect");
  }

  private void awaitRemoved(UUID vm) {
    Awaitility.await()
        .atMost(Duration.ofSeconds(5))
        .untilAsserted(
            () ->
                assertThat(
                        jdbc.queryForObject(
                            "select count(*) from vm_connection where vm_id = ?",
                            Integer.class,
                            vm))
                    .isZero());
  }
}
