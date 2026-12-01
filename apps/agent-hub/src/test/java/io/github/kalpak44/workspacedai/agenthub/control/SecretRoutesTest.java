package io.github.kalpak44.workspacedai.agenthub.control;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import io.github.kalpak44.workspacedai.agenthub.TestCallers;
import io.github.kalpak44.workspacedai.agenthub.TestDatabase;
import io.github.kalpak44.workspacedai.agenthub.WorkspacedAiAgentHubApplication;
import io.github.kalpak44.workspacedai.agenthub.agent.EnrollmentService;
import io.github.kalpak44.workspacedai.agenthub.agent.TestAgent;
import io.github.kalpak44.workspacedai.agenthub.agent.web.InternalRoutesFilter;
import io.github.kalpak44.workspacedai.agenthub.tunnel.Peers;
import io.github.kalpak44.workspacedai.agenthub.vmmanager.FakeVmManager;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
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
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {
      "workspaced.features.control-v1=true",
      "workspaced.features.events-v1=true",
      "workspaced.features.tasks-v1=true",
      "workspaced.features.secrets-v1=true",
      "workspaced.features.state-v1=true",
      "workspaced.agent-hub.control.pod=127.0.0.1"
    })
@Import({TestDatabase.class, TestCallers.class})
class SecretRoutesTest {
  static final FakeVmManager MANAGER = new FakeVmManager();
  static ConfigurableApplicationContext peer;

  @DynamicPropertySource
  static void manager(DynamicPropertyRegistry registry) {
    registry.add("workspaced.agent-hub.vm-manager-url", MANAGER::url);
  }

  @LocalServerPort int port;
  @Autowired EnrollmentService enrollments;
  @Autowired ConnectionStore connections;
  @Autowired ConnectionRepository registry;
  @Autowired JdbcConnectionDetails database;
  @MockitoBean StateControl state;
  final EnvelopeCodec codec = new EnvelopeCodec();
  final JsonMapper json = JsonMapper.builder().build();
  final HttpClient http = HttpClient.newHttpClient();

  @BeforeEach
  void setup() {
    when(state.observe(any(), any(), eq(true), eq(true)))
        .thenReturn(
            json.readTree(
                "{\"revision\":1,\"harness\":{\"image\":\"image:one\",\"environment\":{},\"restartGeneration\":0},\"firewall\":null,\"tasks\":{\"enabled\":true}}"));
  }

  @AfterAll
  static void closePeer() {
    if (peer != null) peer.close();
    MANAGER.close();
  }

  @Test
  void waitsForDurableAcknowledgementAndReturnsCorrelatedHashLists() throws Exception {
    var vm = UUID.randomUUID();
    try (var client = connect(vm, List.of("control.v1", "state.v1", "secrets.v1"))) {
      var welcome = client.envelope();
      assertThat(welcome.path("payload").path("features"))
          .isEqualTo(json.valueToTree(List.of("control.v1", "state.v1", "secrets.v1")));
      assertThat(client.envelope().path("type").asText()).isEqualTo("state.desired");
      assertThat(MANAGER.secretCapabilities.contains(vm)).isTrue();
      var put = post(port, vm, "secrets.put", Map.of("name", "TOKEN", "value", "private"));
      var message = client.envelope();
      assertThat(message.path("type").asText()).isEqualTo("secrets.put");
      assertThat(put).isNotDone();
      client.send(codec.encode("ack", message.path("id").asText(), Map.of(), Instant.now()));
      assertThat(put.get(5, TimeUnit.SECONDS).statusCode()).isEqualTo(200);
      var list = post(port, vm, "secrets.list", Map.of());
      var request = client.envelope();
      var hashes = Map.of("names", List.of(Map.of("name", "TOKEN", "sha256", "a".repeat(64))));
      client.send(codec.encode("ack", request.path("id").asText(), Map.of(), Instant.now()));
      assertThat(list).isNotDone();
      client.send(
          codec.encode("secrets.list.result", request.path("id").asText(), hashes, Instant.now()));
      assertThat(json.readTree(list.get(5, TimeUnit.SECONDS).body()))
          .isEqualTo(json.valueToTree(hashes));
      var deletion = post(port, vm, "secrets.delete", Map.of("name", "TOKEN"));
      request = client.envelope();
      client.send(codec.encode("ack", request.path("id").asText(), Map.of(), Instant.now()));
      assertThat(deletion.get(5, TimeUnit.SECONDS).statusCode()).isEqualTo(200);
    }
    Awaitility.await().atMost(Duration.ofSeconds(5)).until(() -> connections.owner(vm).isEmpty());
    assertThat(
            post(port, vm, "secrets.put", Map.of("name", "TOKEN", "value", "x"))
                .get(5, TimeUnit.SECONDS)
                .statusCode())
        .isEqualTo(409);
    enrollments.revoke(vm);
    assertThat(MANAGER.secretCapabilities.contains(vm)).isTrue();
  }

  @Test
  void refusesWelcomeUntilTheManagerDurablyRecordsCapability() throws Exception {
    var vm = UUID.randomUUID();
    MANAGER.status = 503;
    try (var client = connect(vm, List.of("control.v1", "state.v1", "secrets.v1"))) {
      var error = client.envelope();
      assertThat(error.path("type").asText()).isEqualTo("error");
      assertThat(error.path("payload").path("code").asText()).isEqualTo("unavailable");
      assertThat(MANAGER.secretCapabilities).doesNotContain(vm);
      assertThat(post(port, vm, "secrets.list", Map.of()).get(5, TimeUnit.SECONDS).statusCode())
          .isEqualTo(409);
      MANAGER.status = 0;
      hello(client, List.of("control.v1", "state.v1", "secrets.v1"));
      assertThat(client.envelope().path("type").asText()).isEqualTo("welcome");
      assertThat(MANAGER.secretCapabilities).contains(vm);
    } finally {
      MANAGER.status = 0;
    }
  }

  @Test
  void disconnectAndRemoteRefusalFailWithoutClaimingSuccess() throws Exception {
    var vm = UUID.randomUUID();
    try (var client = connect(vm, List.of("control.v1", "state.v1", "secrets.v1"))) {
      client.envelope();
      assertThat(client.envelope().path("type").asText()).isEqualTo("state.desired");
      var refused = post(port, vm, "secrets.delete", Map.of("name", "TOKEN"));
      var message = client.envelope();
      client.send(
          codec.encode(
              "error",
              message.path("id").asText(),
              Map.of("code", "unavailable", "message", "refused"),
              Instant.now()));
      assertThat(refused.get(5, TimeUnit.SECONDS).statusCode()).isEqualTo(502);
      var pending = post(port, vm, "secrets.put", Map.of("name", "TOKEN", "value", "x"));
      client.envelope();
      client.socket.abort();
      assertThat(pending.get(6, TimeUnit.SECONDS).statusCode()).isEqualTo(502);
    }
  }

  @Test
  void negotiatesAllFeaturesOnceAndStoresTheSelectedCapabilities() throws Exception {
    var vm = UUID.randomUUID();
    var features = List.of("control.v1", "events.v1", "tasks.v1", "state.v1", "secrets.v1");
    try (var client = connect(vm, features)) {
      var welcome = client.envelope();
      assertThat(welcome.path("type").asText()).isEqualTo("welcome");
      assertThat(welcome.path("payload").path("features")).isEqualTo(json.valueToTree(features));
      assertThat(registry.findById(vm).orElseThrow().getCapabilities())
          .containsExactlyElementsOf(features);
      var desired = client.envelope();
      assertThat(desired.path("type").asText()).isEqualTo("state.desired");
      client.send(
          codec.encode(
              "state.applied",
              desired.path("id").asText(),
              Map.of("revision", 1, "result", "ok"),
              Instant.now()));
      assertThat(client.envelope().path("type").asText()).isEqualTo("ack");
      verify(state).observe(eq(vm), any(), eq(true), eq(true));
      verify(state).applied(eq(vm), any());
      var list = post(port, vm, "secrets.list", Map.of());
      var request = client.envelope();
      assertThat(request.path("type").asText()).isEqualTo("secrets.list");
      client.send(
          codec.encode(
              "secrets.list.result",
              request.path("id").asText(),
              Map.of("names", List.of()),
              Instant.now()));
      assertThat(list.get(5, TimeUnit.SECONDS).statusCode()).isEqualTo(200);
    }
  }

  @Test
  void dependenciesMustBeImplementedEnabledAndAnnounced() throws Exception {
    var missingAnnouncement = UUID.randomUUID();
    try (var client = connect(missingAnnouncement, List.of("control.v1", "secrets.v1"))) {
      assertOnlyControl(client.envelope());
      assertThat(MANAGER.secretCapabilities.contains(missingAnnouncement)).isFalse();
      assertThat(
              post(port, missingAnnouncement, "secrets.list", Map.of())
                  .get(5, TimeUnit.SECONDS)
                  .statusCode())
          .isEqualTo(409);
    }
    when(state.observe(any(), any(), eq(true), eq(true))).thenReturn(null);
    var disabledState = UUID.randomUUID();
    try (var client = connect(disabledState, List.of("control.v1", "state.v1", "secrets.v1"))) {
      assertOnlyControl(client.envelope());
      assertThat(MANAGER.secretCapabilities.contains(disabledState)).isFalse();
    }
  }

  @Test
  void forwardsToTheOwningPodAndPreservesTheAcknowledgementAndLoopGuard() throws Exception {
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
                  "--workspaced.features.secrets-v1=true",
                  "--workspaced.agent-hub.control.pod=127.0.0.2",
                  "--workspaced.agent-hub.peers.port=" + port);
    }
    var peerPort = ((WebServerApplicationContext) peer).getWebServer().getPort();
    var vm = UUID.randomUUID();
    try (var client = connect(vm, List.of("control.v1", "state.v1", "secrets.v1"))) {
      client.envelope();
      assertThat(client.envelope().path("type").asText()).isEqualTo("state.desired");
      var forwarded =
          post(peerPort, vm, "secrets.put", Map.of("name", "TOKEN", "value", "private"));
      var message = client.envelope();
      assertThat(forwarded).isNotDone();
      client.send(codec.encode("ack", message.path("id").asText(), Map.of(), Instant.now()));
      assertThat(forwarded.get(5, TimeUnit.SECONDS).statusCode()).isEqualTo(200);
      var guarded =
          http.send(
              request(peerPort, vm, "secrets.list", Map.of()).header(Peers.FORWARDED, "1").build(),
              BodyHandlers.ofString());
      assertThat(guarded.statusCode()).isEqualTo(409);
    }
    var missing =
        post(peerPort, UUID.randomUUID(), "secrets.list", Map.of()).get(5, TimeUnit.SECONDS);
    assertThat(missing.statusCode()).isEqualTo(409);
    assertThat(missing.body()).contains("start the workspace first");
  }

  private void assertOnlyControl(JsonNode welcome) {
    assertThat(welcome.path("payload").path("features"))
        .isEqualTo(json.valueToTree(List.of("control.v1")));
  }

  private ControlClient connect(UUID vm, List<String> capabilities) throws Exception {
    var agent = new TestAgent();
    enrollments.enroll(vm, enrollments.issue(vm).token(), agent.publicKey());
    var timestamp = Instant.now().getEpochSecond();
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
    hello(client, capabilities);
    return client;
  }

  private void hello(ControlClient client, List<String> capabilities) {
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
  }

  private CompletableFuture<HttpResponse<String>> post(
      int targetPort, UUID vm, String type, Map<String, String> payload) {
    return http.sendAsync(request(targetPort, vm, type, payload).build(), BodyHandlers.ofString());
  }

  private HttpRequest.Builder request(
      int targetPort, UUID vm, String type, Map<String, String> payload) {
    return HttpRequest.newBuilder(
            URI.create(
                "http://localhost:" + targetPort + "/api/v1/internal/vms/" + vm + "/messages"))
        .timeout(Duration.ofSeconds(10))
        .header(InternalRoutesFilter.TOKEN_HEADER, TestCallers.VM_MANAGER)
        .header("Content-Type", "application/json")
        .POST(
            BodyPublishers.ofString(
                json.writeValueAsString(Map.of("type", type, "payload", payload))));
  }
}
