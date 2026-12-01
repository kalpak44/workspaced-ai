package io.github.kalpak44.workspacedai.agenthub.control;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import io.github.kalpak44.workspacedai.agenthub.TestCallers;
import io.github.kalpak44.workspacedai.agenthub.TestDatabase;
import io.github.kalpak44.workspacedai.agenthub.WorkspacedAiAgentHubApplication;
import io.github.kalpak44.workspacedai.agenthub.agent.EnrollmentService;
import io.github.kalpak44.workspacedai.agenthub.agent.TestAgent;
import io.github.kalpak44.workspacedai.agenthub.agent.web.InternalRoutesFilter;
import io.github.kalpak44.workspacedai.agenthub.events.EventRateLimiter;
import io.github.kalpak44.workspacedai.agenthub.events.VmEventRepository;
import io.github.kalpak44.workspacedai.agenthub.tunnel.Peers;
import io.micrometer.core.instrument.MeterRegistry;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.jdbc.autoconfigure.JdbcConnectionDetails;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {
      "workspaced.features.control-v1=true",
      "workspaced.features.events-v1=true",
      "workspaced.features.tasks-v1=true",
      "workspaced.features.harness-events-v1=true",
      "workspaced.agent-hub.control.pod=127.0.0.1"
    })
@Import({TestDatabase.class, TestCallers.class})
class EventsRoutesTest {
  private static ConfigurableApplicationContext peer;
  private static final String REQUEST_ID = "01KBDYKGM00000000000000001";
  @LocalServerPort int port;
  @Autowired EnrollmentService enrollments;
  @Autowired ConnectionStore connections;
  @Autowired ConnectionRepository connectionRepository;
  @Autowired VmEventRepository events;
  @Autowired JdbcConnectionDetails database;
  @Autowired MeterRegistry meters;
  @MockitoBean EventRateLimiter rateLimit;
  private final EnvelopeCodec codec = new EnvelopeCodec();
  private final HttpClient http = HttpClient.newHttpClient();
  private final JsonMapper json = JsonMapper.builder().build();

  @BeforeEach
  void startPeer() {
    if (peer == null) {
      peer =
          new SpringApplicationBuilder(WorkspacedAiAgentHubApplication.class, TestCallers.class)
              .run(
                  "--server.port=0",
                  "--spring.datasource.url=" + database.getJdbcUrl(),
                  "--spring.datasource.username=" + database.getUsername(),
                  "--spring.datasource.password=" + database.getPassword(),
                  "--spring.sql.init.mode=never",
                  "--workspaced.features.control-v1=true",
                  "--workspaced.features.events-v1=true",
                  "--workspaced.agent-hub.control.pod=127.0.0.2",
                  "--workspaced.agent-hub.peers.port=" + port);
    }
  }

  @AfterAll
  static void closePeer() {
    if (peer != null) {
      peer.close();
      peer = null;
    }
  }

  @Test
  void harnessEventsRequireSelectionDependenciesAndEnabledFlag() throws Exception {
    var full = List.of("control.v1", "events.v1", "harness-events.v1");
    for (var capabilities :
        List.of(List.of("control.v1", "harness-events.v1"), List.of("control.v1", "events.v1"))) {
      var selected = capabilities.stream().filter(c -> !c.equals("harness-events.v1")).toList();
      try (var client = connect(port, UUID.randomUUID(), capabilities, selected)) {
        var frame =
            codec.encode(
                "event.harness.profile",
                null,
                Map.of("revision", 1, "provider", "openrouter", "live", true),
                Instant.now());
        client.send(frame.duplicate());
        assertError(
            client, "capability_required", codec.decode(FrameCodec.decode(frame).payload()).id());
      }
    }
    try (var client =
        connect(peerPort(), UUID.randomUUID(), full, List.of("control.v1", "events.v1"))) {
      var frame =
          codec.encode(
              "event.harness.completion",
              null,
              Map.of("sessionId", "ses_1", "messageId", "msg_1"),
              Instant.now());
      client.send(frame.duplicate());
      assertError(
          client, "capability_required", codec.decode(FrameCodec.decode(frame).payload()).id());
    }
  }

  @Test
  void negotiatedHarnessEventsAreDurableAndDuplicateDeliveryIsAcknowledged() throws Exception {
    var vm = UUID.randomUUID();
    var full = List.of("control.v1", "events.v1", "harness-events.v1");
    try (var client = connect(port, vm, full, full)) {
      assertThat(connectionRepository.findById(vm).orElseThrow().supportsHarnessEvents()).isTrue();
      for (var entry :
          Map.of(
                  "event.harness.completion", Map.of("sessionId", "ses_1", "messageId", "msg_1"),
                  "event.harness.profile",
                      Map.of("revision", 1, "provider", "openrouter", "live", true))
              .entrySet()) {
        var frame = codec.encode(entry.getKey(), null, entry.getValue(), Instant.now());
        var id = codec.decode(FrameCodec.decode(frame.duplicate()).payload()).id();
        for (int attempt = 0; attempt < 2; attempt++) {
          client.send(frame.duplicate());
          var ack = client.envelope();
          assertThat(ack.path("type").asText()).isEqualTo("ack");
          assertThat(ack.path("re").asText()).isEqualTo(id);
        }
        assertThat(events.findById(id).orElseThrow().getType()).isEqualTo(entry.getKey());
      }
    }
  }

  @Test
  void duplicateEnvelopeIsAckedTwiceWithOneDurableRowAndConflictsAreRefused() throws Exception {
    var vm = UUID.randomUUID();
    try (var client = connect(vm, true)) {
      var event = codec.encode("event.files.changed", null, Map.of("area", "tasks"), Instant.now());
      var original = codec.decode(FrameCodec.decode(event.duplicate()).payload());
      for (int i = 0; i < 2; i++) {
        client.send(event.duplicate());
        var ack = client.envelope();
        assertThat(ack.path("type").asText()).isEqualTo("ack");
        assertThat(ack.path("re").asText()).isEqualTo(original.id());
        assertThat(events.findById(original.id())).isPresent();
      }
      assertThat(events.findAll().stream().filter(e -> e.getId().equals(original.id()))).hasSize(1);
      assertThat(
              meters
                  .get("agent.hub.events")
                  .tags("type", "event.files.changed", "outcome", "stored")
                  .counter()
                  .count())
          .isGreaterThanOrEqualTo(1);
      assertThat(
              meters
                  .get("agent.hub.events")
                  .tags("type", "event.files.changed", "outcome", "duplicate")
                  .counter()
                  .count())
          .isGreaterThanOrEqualTo(1);
      var altered = json.readTree(FrameCodec.decode(event.duplicate()).payload()).deepCopy();
      altered.withObject("payload").put("area", "services");
      client.send(FrameCodec.encode(new FrameCodec.Frame(0, 0, json.writeValueAsBytes(altered))));
      assertError(client, "id_conflict", original.id());
    }
  }

  @Test
  void acceptsEachEventTypeAndRefusesUnnegotiatedEvents() throws Exception {
    var vm = UUID.randomUUID();
    try (var client = connect(vm, true)) {
      for (var entry :
          Map.of(
                  "event.firewall.request", Map.of("requestId", REQUEST_ID, "text", "open 443"),
                  "event.services.status",
                      Map.of("name", "web", "state", "running", "since", Instant.now().toString()))
              .entrySet()) {
        client.send(codec.encode(entry.getKey(), null, entry.getValue(), Instant.now()));
        assertThat(client.envelope().path("type").asText()).isEqualTo("ack");
      }
      client.send(codec.encode("event.task.due", null, taskPayload("Work."), Instant.now()));
      assertThat(client.envelope().path("payload").path("code").asText())
          .isEqualTo("capability_required");
    }
    try (var client = connect(UUID.randomUUID(), false)) {
      var frame = codec.encode("event.files.changed", null, Map.of("area", "tasks"), Instant.now());
      var event = codec.decode(FrameCodec.decode(frame.duplicate()).payload());
      client.send(frame);
      assertError(client, "capability_required", event.id());
      assertThat(events.existsById(event.id())).isFalse();
    }
  }

  @Test
  void rateLimitedEventGetsRetryDelayAndNoAckOrRow() throws Exception {
    var vm = UUID.randomUUID();
    when(rateLimit.retryAfterMs(vm)).thenReturn(100L);
    try (var client = connect(vm, true)) {
      var frame = codec.encode("event.files.changed", null, Map.of("area", "tasks"), Instant.now());
      var event = codec.decode(FrameCodec.decode(frame.duplicate()).payload());
      client.send(frame);
      var error = client.envelope();
      assertThat(error.path("type").asText()).isEqualTo("error");
      assertThat(error.path("re").asText()).isEqualTo(event.id());
      assertThat(error.path("payload").path("code").asText()).isEqualTo("rate_limited");
      assertThat(error.path("payload").path("retryAfterMs").asLong()).isEqualTo(100);
      assertThat(events.existsById(event.id())).isFalse();
      assertThat(
              meters
                  .get("agent.hub.events")
                  .tags("type", "event.files.changed", "outcome", "rate_limited")
                  .counter()
                  .count())
          .isGreaterThanOrEqualTo(1);
    }
  }

  @Test
  void malformedEventPayloadIsRefusedWithoutStoring() throws Exception {
    try (var client = connect(UUID.randomUUID(), true)) {
      var root =
          json.createObjectNode()
              .put("v", 1)
              .put("id", REQUEST_ID)
              .put("type", "event.files.changed")
              .put("ts", Instant.now().toString())
              .putNull("re");
      root.set("payload", json.createObjectNode().put("area", "secrets"));
      client.send(FrameCodec.encode(new FrameCodec.Frame(0, 0, json.writeValueAsBytes(root))));
      assertError(client, "invalid_payload", REQUEST_ID);
      assertThat(events.existsById(REQUEST_ID)).isFalse();
      assertThat(
              meters
                  .get("agent.hub.events")
                  .tags("type", "event.files.changed", "outcome", "refused")
                  .counter()
                  .count())
          .isGreaterThanOrEqualTo(1);
    }
  }

  @Test
  void messagesAreSentLocallyForBothAuthorizedCallersAndAcknowledgementsDoNotLoop()
      throws Exception {
    var vm = UUID.randomUUID();
    try (var client = connect(vm, true)) {
      for (var token : List.of(TestCallers.API, TestCallers.VM_MANAGER)) {
        assertThat(post(port, vm, result(), token).statusCode()).isEqualTo(202);
        var message = client.envelope();
        assertThat(message.path("type").asText()).isEqualTo("firewall.result");
        assertThat(message.path("re").isNull()).isTrue();
        assertThat(message.path("payload")).isEqualTo(json.readTree(result()).path("payload"));
        client.send(codec.encode("ack", message.path("id").asText(), Map.of(), Instant.now()));
      }
      assertThat(
              meters
                  .get("agent.hub.messages.sent")
                  .tags("type", "firewall.result", "outcome", "sent")
                  .counter()
                  .count())
          .isGreaterThanOrEqualTo(2);
    }
  }

  @Test
  void forwardsToTheRegistryOwnerBetweenTwoRealHubInstancesWithLoopGuard() throws Exception {
    var vm = UUID.randomUUID();
    try (var client = connect(vm, true)) {
      assertThat(post(peerPort(), vm, result(), TestCallers.API).statusCode()).isEqualTo(202);
      assertThat(client.envelope().path("type").asText()).isEqualTo("firewall.result");
      assertThat(
              peer.getBean(MeterRegistry.class)
                  .get("agent.hub.messages.sent")
                  .tags("type", "firewall.result", "outcome", "forwarded")
                  .counter()
                  .count())
          .isGreaterThanOrEqualTo(1);
      var guarded =
          http.send(
              request(peerPort(), vm, result(), TestCallers.API)
                  .header(Peers.FORWARDED, "1")
                  .build(),
              BodyHandlers.ofString());
      assertThat(guarded.statusCode()).isEqualTo(404);
      assertThat(post(peerPort(), vm, result(), TestCallers.VM_MANAGER).statusCode())
          .isEqualTo(202);
      assertThat(client.envelope().path("type").asText()).isEqualTo("firewall.result");
    }
  }

  @Test
  void disconnectedIs404AndUnnegotiatedIs409LocallyAndThroughPeer() throws Exception {
    var vm = UUID.randomUUID();
    assertThat(post(port, vm, result(), TestCallers.API).statusCode()).isEqualTo(404);
    try (var client = connect(vm, false)) {
      assertThat(post(port, vm, result(), TestCallers.API).statusCode()).isEqualTo(409);
      assertThat(post(peerPort(), vm, result(), TestCallers.API).statusCode()).isEqualTo(409);
    }
    Awaitility.await().atMost(Duration.ofSeconds(5)).until(() -> connections.owner(vm).isEmpty());
    assertThat(post(peerPort(), vm, result(), TestCallers.API).statusCode()).isEqualTo(404);
    assertThat(
            meters
                .get("agent.hub.messages.sent")
                .tags("type", "firewall.result", "outcome", "no_connection")
                .counter()
                .count())
        .isGreaterThanOrEqualTo(1);
  }

  @Test
  void internalAuthorizationAndBoundedStrictValidationApplyToMessages() throws Exception {
    var vm = UUID.randomUUID();
    assertThat(post(port, vm, result(), "wrong-token").statusCode()).isEqualTo(401);
    assertThat(
            http.send(
                    request(port, vm, result(), TestCallers.API)
                        .header("X-Forwarded-For", "127.0.0.1")
                        .build(),
                    BodyHandlers.ofString())
                .statusCode())
        .isEqualTo(404);
    for (var invalid :
        List.of(
            "{}",
            "{",
            "[]",
            "{\"type\":\"other\",\"payload\":{}}",
            "{\"type\":\"firewall.result\",\"payload\":{}}",
            result() + "{}",
            result().replace("\"type\":", "\"type\":\"firewall.result\",\"type\":"))) {
      var response = post(port, vm, invalid, TestCallers.API);
      assertThat(response.statusCode()).as(invalid).isEqualTo(400);
      assertThat(response.headers().firstValue("Content-Type"))
          .hasValue("application/problem+json");
    }
    assertThat(post(port, vm, " ".repeat(524289), TestCallers.API).statusCode()).isEqualTo(413);
  }

  @Test
  void taskEventsRequireBothCapabilitiesAndValidateTheHashBeforePersistence() throws Exception {
    var vm = UUID.randomUUID();
    var selected = List.of("control.v1", "events.v1", "tasks.v1");
    try (var client = connect(vm, selected, selected)) {
      var frame = codec.encode("event.task.due", null, taskPayload("Do the work."), Instant.now());
      var event = codec.decode(FrameCodec.decode(frame.duplicate()).payload());
      for (int i = 0; i < 2; i++) {
        client.send(frame.duplicate());
        assertThat(client.envelope().path("type").asText()).isEqualTo("ack");
      }
      assertThat(events.findAll().stream().filter(e -> e.getId().equals(event.id()))).hasSize(1);
      var invalid = json.readTree(FrameCodec.decode(frame.duplicate()).payload()).deepCopy();
      var invalidId = Ulids.next(Instant.now());
      invalid.withObject("").put("id", invalidId);
      invalid.withObject("payload").put("sha256", "0".repeat(64));
      client.send(FrameCodec.encode(new FrameCodec.Frame(0, 0, json.writeValueAsBytes(invalid))));
      assertError(client, "invalid_payload", invalidId);
      assertThat(events.existsById(invalidId)).isFalse();
    }
    try (var client =
        connect(UUID.randomUUID(), List.of("control.v1", "tasks.v1"), List.of("control.v1"))) {
      var frame = codec.encode("event.task.due", null, taskPayload("Work."), Instant.now());
      var event = codec.decode(FrameCodec.decode(frame.duplicate()).payload());
      client.send(frame);
      assertError(client, "capability_required", event.id());
      assertThat(events.existsById(event.id())).isFalse();
    }
  }

  private Map<String, String> taskPayload(String prompt) throws Exception {
    return Map.of(
        "task",
        "daily",
        "minute",
        Instant.now().truncatedTo(ChronoUnit.MINUTES).toString(),
        "prompt",
        prompt,
        "sha256",
        HexFormat.of()
            .formatHex(
                MessageDigest.getInstance("SHA-256")
                    .digest(prompt.getBytes(StandardCharsets.UTF_8))));
  }

  private ControlClient connect(UUID vm, boolean events) throws Exception {
    var capabilities = events ? List.of("control.v1", "events.v1") : List.of("control.v1");
    return connect(port, vm, capabilities, capabilities);
  }

  private ControlClient connect(UUID vm, List<String> capabilities, List<String> selected)
      throws Exception {
    return connect(port, vm, capabilities, selected);
  }

  private ControlClient connect(
      int targetPort, UUID vm, List<String> capabilities, List<String> selected) throws Exception {
    var agent = new TestAgent();
    enrollments.enroll(vm, enrollments.issue(vm).token(), agent.publicKey());
    long timestamp = Instant.now().getEpochSecond();
    var client =
        ControlClient.open(
                URI.create("ws://localhost:" + targetPort + "/api/v1/agent/connect"),
                Map.of(
                    "X-Agent-Vm",
                    vm.toString(),
                    "X-Agent-Timestamp",
                    Long.toString(timestamp),
                    "X-Agent-Signature-V2",
                    agent.sign("GET", "/api/v1/agent/connect", timestamp, new byte[0])))
            .get(5, TimeUnit.SECONDS);
    client.send(
        codec.encode(
            "hello",
            null,
            Map.of(
                "supervisorVersion",
                "test",
                "capabilities",
                capabilities,
                "observedRevision",
                0,
                "bootId",
                UUID.randomUUID().toString()),
            Instant.now()));
    var welcome = client.envelope();
    assertThat(welcome.path("payload").path("features")).isEqualTo(json.valueToTree(selected));
    return client;
  }

  private void assertError(ControlClient client, String code, String re) throws Exception {
    var response = client.envelope();
    assertThat(response.path("type").asText()).isEqualTo("error");
    assertThat(response.path("re").asText()).isEqualTo(re);
    assertThat(response.path("payload").path("code").asText()).isEqualTo(code);
  }

  private HttpRequest.Builder request(int targetPort, UUID vm, String body, String token) {
    return HttpRequest.newBuilder(
            URI.create(
                "http://localhost:" + targetPort + "/api/v1/internal/vms/" + vm + "/messages"))
        .timeout(Duration.ofSeconds(5))
        .header(InternalRoutesFilter.TOKEN_HEADER, token)
        .header("Content-Type", "application/json")
        .POST(BodyPublishers.ofString(body));
  }

  private HttpResponse<String> post(int targetPort, UUID vm, String body, String token)
      throws Exception {
    return http.send(request(targetPort, vm, body, token).build(), BodyHandlers.ofString());
  }

  private String result() {
    return "{\"type\":\"firewall.result\",\"payload\":{\"requestId\":\""
        + REQUEST_ID
        + "\",\"text\":\"applied\"}}";
  }

  private int peerPort() {
    return ((WebServerApplicationContext) peer).getWebServer().getPort();
  }
}
