package io.github.kalpak44.workspacedai.agenthub.control;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import io.github.kalpak44.workspacedai.agenthub.TestCallers;
import io.github.kalpak44.workspacedai.agenthub.TestDatabase;
import io.github.kalpak44.workspacedai.agenthub.agent.EnrollmentService;
import io.github.kalpak44.workspacedai.agenthub.agent.TestAgent;
import io.github.kalpak44.workspacedai.agenthub.vmmanager.Heartbeat;
import io.github.kalpak44.workspacedai.agenthub.vmmanager.VmManagerClient;
import io.github.kalpak44.workspacedai.agenthub.vmmanager.VmManagerException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {
      "workspaced.features.control-v1=true",
      "workspaced.features.events-v1=true",
      "workspaced.features.tasks-v1=true",
      "workspaced.features.state-v1=true",
      "workspaced.features.streams-v1=true",
      "workspaced.features.harness-events-v1=true"
    })
@Import({TestDatabase.class, TestCallers.class})
class StateRoutesTest {
  @LocalServerPort int port;
  @Autowired EnrollmentService enrollments;
  @Autowired ConnectionRepository connections;
  @Autowired ControlSocketHandler control;
  @MockitoBean VmManagerClient manager;
  final EnvelopeCodec codec = new EnvelopeCodec();
  final JsonMapper json = JsonMapper.builder().build();
  final JsonNode desired =
      json.readTree(
          """
      {"revision":1,"harness":{"image":"image:one","environment":{"USER_TIMEZONE":"UTC"},"restartGeneration":0},"firewall":null,"tasks":{"enabled":true}}
      """);

  @BeforeEach
  void setup() {
    when(manager.observeState(any(), anyLong(), eq(true), eq(true))).thenReturn(desired);
    when(manager.heartbeat(any(), any(), any(), any())).thenReturn(new Heartbeat("READY", null));
  }

  @Test
  void negotiatesTasksStateStreamsAndHarnessEventsTogetherAndRecordsSelectedFeatures()
      throws Exception {
    var vm = UUID.randomUUID();
    var features =
        List.of(
            "control.v1", "events.v1", "tasks.v1", "state.v1", "streams.v1", "harness-events.v1");
    try (var client = connect(vm, features, features)) {
      var state = client.envelope();
      assertThat(state.path("type").asText()).isEqualTo("state.desired");
      assertThat(connections.findById(vm).orElseThrow().getCapabilities())
          .containsExactlyElementsOf(features);
      assertThat(connections.findById(vm).orElseThrow().supportsHarnessEvents()).isTrue();
      var stream = control.streams(vm).open("http", "GET", "/api/session", Map.of());
      var open = FrameCodec.decode(ByteBuffer.wrap((byte[]) client.next()));
      assertThat(open.type()).isEqualTo(1);
      assertThat(open.stream()).isEqualTo(stream.id());
      client.send(
          codec.encode(
              "event.task.due",
              null,
              Map.of(
                  "task", "daily",
                  "minute", "2026-12-01T09:00:00Z",
                  "prompt", "",
                  "sha256", "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"),
              Instant.now()));
      assertThat(client.envelope().path("type").asText()).isEqualTo("ack");
      client.send(
          codec.encode(
              "state.applied",
              state.path("id").asText(),
              Map.of("revision", 1, "result", "ok"),
              Instant.now()));
      assertThat(client.envelope().path("type").asText()).isEqualTo("ack");
      verify(manager).stateApplied(vm, 1, "ok");
      client.send(
          codec.encode(
              "event.harness.completion",
              null,
              Map.of("sessionId", "ses_one", "messageId", "msg_one"),
              Instant.now()));
      assertThat(client.envelope().path("type").asText()).isEqualTo("ack");
      client.send(
          FrameCodec.encode(
              new FrameCodec.Frame(
                  1,
                  stream.id(),
                  "{\"kind\":\"http\",\"status\":200,\"headers\":{}}"
                      .getBytes(StandardCharsets.UTF_8))));
      assertThat(stream.awaitHead().path("status").asInt()).isEqualTo(200);
    }
  }

  @Test
  void sendsStateAfterWelcomeRelaysApplicationAndSuppressesHeartbeatCommands() throws Exception {
    var vm = UUID.randomUUID();
    try (var client = connect(vm, true)) {
      var state = client.envelope();
      assertThat(state.path("type").asText()).isEqualTo("state.desired");
      assertThat(state.path("re").isNull()).isTrue();
      assertThat(state.path("payload")).isEqualTo(desired);
      client.send(codec.encode("ack", state.path("id").asText(), Map.of(), Instant.now()));
      client.send(codec.encode("heartbeat", null, heartbeat(0), Instant.now()));
      client.send(
          codec.encode(
              "state.applied",
              state.path("id").asText(),
              Map.of("revision", 1, "result", "ok"),
              Instant.now()));
      // Any heartbeat.result or ack-of-ack would precede this application ack.
      assertThat(client.envelope().path("type").asText()).isEqualTo("ack");
      verify(manager).stateApplied(vm, 1, "ok");
      verify(manager).observeState(vm, 0, false, true);
      when(manager.observeState(vm, 0, false, true)).thenReturn(desired);
      client.send(codec.encode("heartbeat", null, heartbeat(0), Instant.now()));
      assertThat(client.envelope().path("type").asText()).isEqualTo("state.desired");
      assertThat(post(vm, desired).statusCode()).isEqualTo(202);
      assertThat(client.envelope().path("payload")).isEqualTo(desired);
    }
  }

  @Test
  void keepsLegacyHeartbeatCommandsAndRefusesStateWithoutNegotiation() throws Exception {
    var vm = UUID.randomUUID();
    try (var client = connect(vm, false)) {
      client.send(codec.encode("heartbeat", null, heartbeat(0), Instant.now()));
      assertThat(client.envelope().path("type").asText()).isEqualTo("heartbeat.result");
      client.send(
          codec.encode(
              "state.applied", null, Map.of("revision", 1, "result", "ok"), Instant.now()));
      assertThat(client.envelope().path("payload").path("code").asText())
          .isEqualTo("capability_required");
      assertThat(post(vm, desired).statusCode()).isEqualTo(409);
      verify(manager, never()).stateApplied(any(), anyLong(), any());
    }
  }

  @Test
  void backendDisabledDoesNotSelectStateAndUnavailableApplicationIsNotAcked() throws Exception {
    var legacyVm = UUID.randomUUID();
    when(manager.observeState(eq(legacyVm), anyLong(), eq(true), eq(true))).thenReturn(null);
    try (var client = connect(legacyVm, true, false)) {
      client.send(codec.encode("heartbeat", null, heartbeat(0), Instant.now()));
      assertThat(client.envelope().path("type").asText()).isEqualTo("heartbeat.result");
    }
    var vm = UUID.randomUUID();
    try (var client = connect(vm, true)) {
      client.envelope();
      doThrow(new VmManagerException("unavailable")).when(manager).stateApplied(vm, 1, "failed");
      client.send(
          codec.encode(
              "state.applied", null, Map.of("revision", 1, "result", "failed"), Instant.now()));
      var refused = client.envelope();
      assertThat(refused.path("type").asText()).isEqualTo("error");
      assertThat(refused.path("payload").path("code").asText()).isEqualTo("unavailable");
    }
  }

  private Map<String, Object> heartbeat(long revision) {
    return Map.of(
        "observedRevision",
        revision,
        "clockOffsetMs",
        0,
        "harness",
        Map.of("running", true, "healthy", true, "imageId", "sha256:test"));
  }

  private ControlClient connect(UUID vm, boolean state) throws Exception {
    return connect(vm, state, state);
  }

  private ControlClient connect(UUID vm, boolean announced, boolean selected) throws Exception {
    return connect(
        vm,
        announced ? List.of("control.v1", "state.v1") : List.of("control.v1"),
        selected ? List.of("control.v1", "state.v1") : List.of("control.v1"));
  }

  private ControlClient connect(UUID vm, List<String> announced, List<String> selected)
      throws Exception {
    var agent = new TestAgent();
    enrollments.enroll(vm, enrollments.issue(vm).token(), agent.publicKey());
    long timestamp = Instant.now().getEpochSecond();
    var client =
        ControlClient.open(
                URI.create("ws://localhost:" + port + "/api/v1/agent/connect"),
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
                announced,
                "observedRevision",
                0,
                "bootId",
                UUID.randomUUID().toString()),
            Instant.now()));
    assertThat(client.envelope().path("payload").path("features"))
        .isEqualTo(json.valueToTree(selected));
    return client;
  }

  private HttpResponse<String> post(UUID vm, JsonNode payload) throws Exception {
    return HttpClient.newHttpClient()
        .send(
            HttpRequest.newBuilder(
                    URI.create(
                        "http://localhost:" + port + "/api/v1/internal/vms/" + vm + "/messages"))
                .timeout(Duration.ofSeconds(5))
                .header("X-Agent-Hub-Token", TestCallers.VM_MANAGER)
                .header("Content-Type", "application/json")
                .POST(
                    HttpRequest.BodyPublishers.ofString(
                        json.writeValueAsString(
                            Map.of("type", "state.desired", "payload", payload))))
                .build(),
            BodyHandlers.ofString());
  }
}
