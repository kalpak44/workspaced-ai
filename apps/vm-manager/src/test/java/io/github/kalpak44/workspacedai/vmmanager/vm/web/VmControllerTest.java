package io.github.kalpak44.workspacedai.vmmanager.vm.web;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.kalpak44.workspacedai.vmmanager.TestDatabase;
import io.github.kalpak44.workspacedai.vmmanager.hetzner.FakeHetzner;
import io.github.kalpak44.workspacedai.vmmanager.vault.FakeVault;
import io.github.kalpak44.workspacedai.vmmanager.vm.web.dto.HarnessDto;
import io.github.kalpak44.workspacedai.vmmanager.vm.web.dto.VmDto;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/** End to end on a random port, with Hetzner answered by a local fake. */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT)
@Import(TestDatabase.class)
class VmControllerTest {

  private static final JsonMapper JSON = JsonMapper.builder().findAndAddModules().build();
  private static final FakeHetzner HETZNER = new FakeHetzner();
  private static final FakeVault VAULT = new FakeVault();
  private static final UUID USER = UUID.randomUUID();
  // Closes the userId string it follows, so a body reads USER + KEY + "}".
  private static final String KEY = "\",\"openRouterApiKey\":\"sk-or-v1-test\"";
  private static final String IMAGE = "ghcr.io/kalpak44/workspaced-ai-harness:85c2bd5";

  @DynamicPropertySource
  static void hetzner(DynamicPropertyRegistry registry) {
    registry.add("workspaced.hetzner.token", () -> "t0ken");
    registry.add("workspaced.hetzner.base-url", HETZNER::url);
    registry.add("workspaced.vault.url", VAULT::url);
    registry.add("workspaced.vault.token", () -> FakeVault.ROOT_TOKEN);
    registry.add("workspaced.harness.image", () -> IMAGE);
  }

  @AfterAll
  static void stop() {
    HETZNER.close();
    VAULT.close();
  }

  @LocalServerPort int port;

  private final HttpClient http = HttpClient.newHttpClient();

  @Test
  void recordsSecretCapabilityIdempotentlyAndReadsOwnershipWhileStopped() throws Exception {
    var created =
        send(
            "POST",
            "",
            "{\"workspaceId\":\"" + UUID.randomUUID() + "\",\"userId\":\"" + USER + KEY + "}");
    assertThat(created.statusCode()).isEqualTo(201);
    var id = JSON.readValue(created.body(), VmDto.class).id();
    var route = "/" + id + "/secret-ownership";
    var initial = send("GET", route, null);
    assertThat(initial.statusCode()).isEqualTo(200);
    assertThat(JSON.readTree(initial.body()).path("known").asBoolean()).isFalse();
    assertThat(send("POST", route + "/capability", null).statusCode()).isEqualTo(200);
    assertThat(send("POST", route + "/capability", null).statusCode()).isEqualTo(200);
    assertThat(send("POST", "/" + id + "/stop", null).statusCode()).isEqualTo(202);
    var owned = send("GET", route, null);
    assertThat(owned.statusCode()).isEqualTo(200);
    assertThat(JSON.readTree(owned.body()))
        .isEqualTo(JSON.readTree("{\"known\":true,\"migrated\":false,\"names\":[]}"));
    var missing = "/" + UUID.randomUUID() + "/secret-ownership";
    assertThat(send("GET", missing, null).statusCode()).isEqualTo(404);
    assertThat(send("POST", missing + "/capability", null).statusCode()).isEqualTo(404);
  }

  @Test
  void createsAChatGptSetupWithoutAnyProviderCredential() throws Exception {
    var response =
        send(
            "POST",
            "",
            "{\"workspaceId\":\""
                + UUID.randomUUID()
                + "\",\"userId\":\""
                + USER
                + "\",\"environment\":{\"WORKSPACED_AI_PROVIDER\":\"openai-chatgpt\"}}");
    assertThat(response.statusCode()).isEqualTo(201);
    var id = JSON.readValue(response.body(), VmDto.class).id();
    var harness = JSON.readValue(send("GET", "/" + id + "/harness", null).body(), HarnessDto.class);
    assertThat(harness.environment())
        .containsEntry("WORKSPACED_AI_PROVIDER", "openai-chatgpt")
        .doesNotContainKeys("OPENROUTER_API_KEY", "OPENAI_API_KEY");
  }

  @Test
  void bindsProfileAndKeyAtomicallyAndAcceptsOnlyMatchingReadiness() throws Exception {
    var created =
        send(
            "POST",
            "",
            "{\"workspaceId\":\"" + UUID.randomUUID() + "\",\"userId\":\"" + USER + KEY + "}");
    var id = JSON.readValue(created.body(), VmDto.class).id();
    assertThat(
            send(
                    "PUT",
                    "/" + id + "/provider-binding",
                    "{\"revision\":1,\"provider\":\"openai\",\"key\":\"inert-openai\"}")
                .statusCode())
        .isEqualTo(202);
    // A re-sent binding is accepted again without touching the restart already under way.
    assertThat(
            send(
                    "PUT",
                    "/" + id + "/provider-binding",
                    "{\"revision\":1,\"provider\":\"openai\",\"key\":\"inert-openai\"}")
                .statusCode())
        .isEqualTo(202);
    var harness = JSON.readValue(send("GET", "/" + id + "/harness", null).body(), HarnessDto.class);
    assertThat(harness.revision()).isEqualTo(1L);
    assertThat(harness.environment())
        .containsEntry("WORKSPACED_AI_PROVIDER", "openai")
        .containsEntry("OPENAI_API_KEY", "inert-openai")
        .doesNotContainKey("OPENROUTER_API_KEY");
    send("POST", "/" + id + "/ready", null);
    send("POST", "/" + id + "/ready-binding", "{\"revision\":0}");
    assertThat(send("GET", "/" + id + "/provider-binding", null).body())
        .doesNotContain("inert-openai")
        .contains("\"readyRevision\":null");
    send("POST", "/" + id + "/ready-binding", "{\"revision\":1}");
    assertThat(send("GET", "/" + id + "/provider-binding", null).body())
        .contains("\"readyRevision\":1");
    assertThat(
            send(
                    "PUT",
                    "/" + id + "/provider-binding",
                    "{\"revision\":2,\"provider\":\"openrouter\",\"key\":\"inert-router\"}")
                .statusCode())
        .isEqualTo(202);
    send("POST", "/" + id + "/ready-binding", "{\"revision\":1}");
    assertThat(send("GET", "/" + id + "/provider-binding", null).body())
        .contains("\"revision\":2")
        .contains("\"readyRevision\":null");
    harness = JSON.readValue(send("GET", "/" + id + "/harness", null).body(), HarnessDto.class);
    assertThat(harness.environment())
        .containsEntry("WORKSPACED_AI_PROVIDER", "openrouter")
        .containsEntry("OPENROUTER_API_KEY", "inert-router")
        .doesNotContainKey("OPENAI_API_KEY");
    assertThat(
            send(
                    "PUT",
                    "/" + id + "/provider-binding",
                    "{\"revision\":1,\"provider\":\"openai\",\"key\":\"stale\"}")
                .statusCode())
        .isEqualTo(409);
  }

  @Test
  void createsOneVmPerOwner() throws Exception {
    var owner = UUID.randomUUID().toString();
    var first =
        send("POST", "", "{\"workspaceId\":\"" + owner + "\",\"userId\":\"" + USER + KEY + "}");
    assertThat(first.statusCode()).isEqualTo(201);
    var vm = JSON.readValue(first.body(), VmDto.class);
    assertThat(vm.status()).isEqualTo("PROVISIONING");
    assertThat(vm.serverType()).isEqualTo("cx23");
    assertThat(first.headers().firstValue("Location"))
        .hasValueSatisfying(location -> assertThat(location).endsWith("/vms/" + vm.id()));
    var server = HETZNER.servers.get(vm.serverId());
    assertThat(server.path("labels").path("workspace-id").asString()).isEqualTo(owner);
    assertThat(server.path("labels").path("user-id").asString()).isEqualTo(USER.toString());
    assertThat(vm.ipv4()).isEqualTo(server.path("public_net").path("ipv4").path("ip").asString());

    var again =
        send(
            "POST",
            "",
            "{\"workspaceId\":\""
                + owner
                + "\",\"userId\":\""
                + USER
                + KEY
                + ",\"serverType\":\"cx33\"}");
    assertThat(again.statusCode()).isEqualTo(200);
    assertThat(JSON.readValue(again.body(), VmDto.class).id()).isEqualTo(vm.id());
    assertThat(HETZNER.servers.values())
        .filteredOn(s -> s.path("labels").path("workspace-id").asString().equals(owner))
        .hasSize(1);

    var listed = send("GET", "?workspaceId=" + owner, null);
    assertThat(JSON.readValue(listed.body(), new TypeReference<List<VmDto>>() {}))
        .extracting(VmDto::id)
        .containsExactly(vm.id());
  }

  @Test
  void followsReadyRestartAndHeartbeat() throws Exception {
    var vm = create();
    assertThat(vm.lastSeenAt()).isNull();

    var ready = JSON.readValue(send("POST", "/" + vm.id() + "/ready", null).body(), VmDto.class);
    assertThat(ready.status()).isEqualTo("READY");
    assertThat(ready.lastSeenAt()).isNotNull();

    var restart = send("POST", "/" + vm.id() + "/restart", null);
    assertThat(restart.statusCode()).isEqualTo(202);
    assertThat(JSON.readValue(restart.body(), VmDto.class).status()).isEqualTo("RESTARTING");

    var stop = send("POST", "/" + vm.id() + "/stop", null);
    assertThat(stop.statusCode()).isEqualTo(202);
    assertThat(JSON.readValue(stop.body(), VmDto.class).status()).isEqualTo("STOPPED");
    var start = send("POST", "/" + vm.id() + "/start", null);
    assertThat(start.statusCode()).isEqualTo(202);
    assertThat(JSON.readValue(start.body(), VmDto.class).status()).isEqualTo("PROVISIONING");
    send("POST", "/" + vm.id() + "/restart", null);

    var heartbeat = send("POST", "/" + vm.id() + "/heartbeat", null);
    assertThat(heartbeat.statusCode()).isEqualTo(200);
    var beat = JSON.readTree(heartbeat.body());
    assertThat(beat.path("status").asString()).isEqualTo("RESTARTING");
    // No rules set, so the VM is handed an empty list to apply rather than none at all.
    assertThat(beat.path("firewall").isArray()).isTrue();
    assertThat(beat.path("firewall")).isEmpty();
    var seen = JSON.readValue(send("GET", "/" + vm.id(), null).body(), VmDto.class);
    assertThat(seen.lastSeenAt()).isAfterOrEqualTo(ready.lastSeenAt());
  }

  @Test
  void answersHetznersMetricsWithTheMemoryTheHeartbeatCarried() throws Exception {
    var vm = create();
    var beat =
        send(
            "POST",
            "/" + vm.id() + "/heartbeat",
            "{\"memory\":{\"totalBytes\":4096,\"availableBytes\":1024}}");
    assertThat(beat.statusCode()).isEqualTo(200);

    var response = send("GET", "/" + vm.id() + "/metrics?range=1h", null);
    assertThat(response.statusCode()).isEqualTo(200);
    var metrics = JSON.readTree(response.body());
    assertThat(metrics.path("cores").asInt()).isEqualTo(2);
    assertThat(metrics.path("timestamps")).hasSize(2);
    assertThat(metrics.path("series").path("cpu").get(0).asDouble()).isEqualTo(75.0);
    assertThat(metrics.path("memory").path("availableBytes").asLong()).isEqualTo(1024);

    assertThat(send("GET", "/" + vm.id() + "/metrics?range=1y", null).statusCode()).isEqualTo(400);
    assertThat(
            send("POST", "/" + vm.id() + "/heartbeat", "{\"memory\":{\"totalBytes\":0}}")
                .statusCode())
        .isEqualTo(400);
    assertThat(send("GET", "/" + UUID.randomUUID() + "/metrics", null).statusCode()).isEqualTo(404);
  }

  @Test
  void deletesAndThenNoLongerFindsIt() throws Exception {
    var vm = create();
    assertThat(send("DELETE", "/" + vm.id(), null).statusCode()).isEqualTo(204);
    assertThat(HETZNER.servers).doesNotContainKey(vm.serverId());
    assertThat(send("GET", "/" + vm.id(), null).statusCode()).isEqualTo(404);
    assertThat(send("DELETE", "/" + vm.id(), null).statusCode()).isEqualTo(404);
    assertThat(send("POST", "/" + vm.id() + "/ready", null).statusCode()).isEqualTo(404);
    assertThat(send("POST", "/" + vm.id() + "/restart", null).statusCode()).isEqualTo(404);
    assertThat(send("POST", "/" + vm.id() + "/stop", null).statusCode()).isEqualTo(404);
    assertThat(send("POST", "/" + vm.id() + "/start", null).statusCode()).isEqualTo(404);
    assertThat(send("POST", "/" + vm.id() + "/heartbeat", null).statusCode()).isEqualTo(404);
    assertThat(send("GET", "/" + vm.id() + "/harness", null).statusCode()).isEqualTo(404);
  }

  @Test
  void handsTheHarnessItsImageAndEveryValueAndListsNoneOfTheSystemOnes() throws Exception {
    var response =
        send(
            "POST",
            "",
            "{\"workspaceId\":\""
                + UUID.randomUUID()
                + "\",\"userId\":\""
                + USER
                + KEY
                + ",\"environment\":{\"OPENROUTER_BASE_URL\":\"https://or\","
                + "\"OPENCODE_PASSWORD\":\"harness-pw\"}}");
    assertThat(response.statusCode()).isEqualTo(201);
    var vm = JSON.readValue(response.body(), VmDto.class);
    var secrets = "/" + vm.id() + "/secrets";
    assertThat(VAULT.entries.get("workspaced-ai/vms/" + vm.id() + "/system"))
        .containsOnlyKeys("OPENROUTER_BASE_URL", "OPENCODE_PASSWORD");
    assertThat(
            send("POST", secrets, "{\"name\":\"GITHUB_TOKEN\",\"value\":\"ghp_x\"}").statusCode())
        .isEqualTo(201);
    for (var name : new String[] {"OPENROUTER_BASE_URL", "OPENCODE_CONFIG"}) {
      var refused = send("POST", secrets, "{\"name\":\"" + name + "\",\"value\":\"v\"}");
      assertThat(refused.statusCode()).isEqualTo(409);
      assertThat(refused.body()).contains(name);
    }
    assertThat(send("GET", secrets, null).body()).doesNotContain("OPENROUTER_BASE_URL", "OPENCODE");

    var harness = send("GET", "/" + vm.id() + "/harness", null);

    assertThat(harness.statusCode()).isEqualTo(200);
    var body = JSON.readValue(harness.body(), HarnessDto.class);
    assertThat(body.image()).isEqualTo(IMAGE);
    assertThat(body.environment())
        .containsExactlyInAnyOrderEntriesOf(
            Map.of(
                "OPENROUTER_API_KEY", "sk-or-v1-test",
                "GITHUB_TOKEN", "ghp_x",
                "OPENROUTER_BASE_URL", "https://or",
                "OPENCODE_PASSWORD", "harness-pw",
                "WORKSPACE_IP", vm.ipv4()));

    send("DELETE", "/" + vm.id(), null);
    assertThat(VAULT.entries)
        .doesNotContainKeys(
            "workspaced-ai/vms/" + vm.id(), "workspaced-ai/vms/" + vm.id() + "/system");
  }

  @Test
  void givesAVmCreatedWithoutAnEnvironmentAPassword() throws Exception {
    var vm = create();

    var first =
        JSON.readValue(send("GET", "/" + vm.id() + "/harness", null).body(), HarnessDto.class);
    var second =
        JSON.readValue(send("GET", "/" + vm.id() + "/harness", null).body(), HarnessDto.class);

    assertThat(first.environment().get("OPENCODE_PASSWORD"))
        .isNotBlank()
        .isEqualTo(second.environment().get("OPENCODE_PASSWORD"));
  }

  @Test
  void rejectsAnInvalidEnvironment() throws Exception {
    for (var environment :
        new String[] {"{\"1BAD\":\"v\"}", "{\"A-B\":\"v\"}", "{\"OK\":null}", "[]"}) {
      var response =
          send(
              "POST",
              "",
              "{\"workspaceId\":\""
                  + UUID.randomUUID()
                  + "\",\"userId\":\""
                  + USER
                  + KEY
                  + ",\"environment\":"
                  + environment
                  + "}");
      assertThat(response.statusCode()).as(environment).isEqualTo(400);
    }
  }

  @Test
  void keepsTheKeyInVaultAndManagesTheRestOfItsSecrets() throws Exception {
    var vm = create();
    var secrets = "/" + vm.id() + "/secrets";
    assertThat(VAULT.entries.get("workspaced-ai/vms/" + vm.id()))
        .containsEntry("OPENROUTER_API_KEY", "sk-or-v1-test");

    var added = send("POST", secrets, "{\"name\":\"GITHUB_TOKEN\",\"value\":\"ghp_x\"}");
    assertThat(added.statusCode()).isEqualTo(201);
    assertThat(added.headers().firstValue("Location"))
        .hasValueSatisfying(location -> assertThat(location).endsWith(secrets + "/GITHUB_TOKEN"));
    assertThat(added.body()).doesNotContain("ghp_x");
    assertThat(send("POST", secrets, "{\"name\":\"GITHUB_TOKEN\",\"value\":\"y\"}").statusCode())
        .isEqualTo(409);

    var listed = send("GET", secrets, null);
    assertThat(listed.body())
        .isEqualTo(
            "[{\"name\":\"OPENROUTER_API_KEY\",\"system\":true},"
                + "{\"name\":\"GITHUB_TOKEN\",\"system\":false}]");

    assertThat(send("PUT", secrets + "/provider-key", "{\"value\":\"rotated-key\"}").statusCode())
        .isEqualTo(204);
    assertThat(VAULT.entries.get("workspaced-ai/vms/" + vm.id()))
        .containsEntry("OPENROUTER_API_KEY", "rotated-key")
        .containsEntry("GITHUB_TOKEN", "ghp_x");
    assertThat(send("PUT", secrets + "/provider-key", "{\"value\":\" \"}").statusCode())
        .isEqualTo(400);
    assertThat(send("DELETE", secrets + "/OPENROUTER_API_KEY", null).statusCode()).isEqualTo(409);
    assertThat(send("DELETE", secrets + "/GITHUB_TOKEN", null).statusCode()).isEqualTo(204);
    assertThat(send("DELETE", secrets + "/GITHUB_TOKEN", null).statusCode()).isEqualTo(404);

    assertThat(send("DELETE", "/" + vm.id(), null).statusCode()).isEqualTo(204);
    assertThat(VAULT.entries).doesNotContainKey("workspaced-ai/vms/" + vm.id());
    assertThat(send("GET", secrets, null).statusCode()).isEqualTo(404);
  }

  @Test
  void rejectsAnInvalidSecret() throws Exception {
    var secrets = "/" + create().id() + "/secrets";
    for (var body :
        new String[] {
          "{\"name\":\"1BAD\",\"value\":\"v\"}",
          "{\"name\":\"A-B\",\"value\":\"v\"}",
          "{\"name\":\"OK\",\"value\":\"\"}"
        }) {
      assertThat(send("POST", secrets, body).statusCode()).isEqualTo(400);
    }
  }

  @Test
  void createsNoVmWithoutAKey() throws Exception {
    var response =
        send(
            "POST",
            "",
            "{\"workspaceId\":\"" + UUID.randomUUID() + "\",\"userId\":\"" + USER + "\"}");
    assertThat(response.statusCode()).isEqualTo(400);
  }

  @Test
  void rejectsAMissingOrMalformedWorkspaceId() throws Exception {
    var valid = "\"userId\":\"" + USER + KEY;
    for (var body :
        new String[] {
          "{" + valid + "}",
          "{\"workspaceId\":\"not-a-uuid\"," + valid + "}",
          "{\"workspaceId\":\"" + UUID.randomUUID() + "\"}"
        }) {
      var response = send("POST", "", body);
      assertThat(response.statusCode()).isEqualTo(400);
      assertThat(response.headers().firstValue("Content-Type"))
          .hasValueSatisfying(type -> assertThat(type).startsWith("application/problem+json"));
    }
  }

  @Test
  void rejectsAServerTypeNotOffered() throws Exception {
    var response =
        send(
            "POST",
            "",
            "{\"workspaceId\":\""
                + UUID.randomUUID()
                + "\",\"userId\":\""
                + USER
                + KEY
                + ",\"serverType\":\"cx53\"}");
    assertThat(response.statusCode()).isEqualTo(400);
    assertThat(response.body()).contains("cx23, cx33");
  }

  @Test
  void rejectsAProviderNotOffered() throws Exception {
    var response =
        send(
            "POST",
            "",
            "{\"workspaceId\":\""
                + UUID.randomUUID()
                + "\",\"userId\":\""
                + USER
                + KEY
                + ",\"provider\":\"aws\"}");
    assertThat(response.statusCode()).isEqualTo(400);
    assertThat(response.body()).contains("choose one of hetzner");
  }

  @Test
  void createsAtHetznerWhenNoProviderIsNamed() throws Exception {
    var response =
        send(
            "POST",
            "",
            "{\"workspaceId\":\"" + UUID.randomUUID() + "\",\"userId\":\"" + USER + KEY + "}");
    assertThat(response.statusCode()).isEqualTo(201);
    assertThat(response.body()).contains("\"provider\":\"hetzner\"");
  }

  @Test
  void createsTheSizeAsked() throws Exception {
    var response =
        send(
            "POST",
            "",
            "{\"workspaceId\":\""
                + UUID.randomUUID()
                + "\",\"userId\":\""
                + USER
                + KEY
                + ",\"serverType\":\"cx33\"}");
    assertThat(JSON.readValue(response.body(), VmDto.class).serverType()).isEqualTo("cx33");
  }

  @Test
  void streamsExistingVmsOnConnect() throws Exception {
    var vm = create();
    var request =
        HttpRequest.newBuilder(URI.create(base() + "/events"))
            .header("Accept", "text/event-stream")
            .build();
    try (var lines = http.send(request, BodyHandlers.ofLines()).body()) {
      var first =
          lines
              .filter(line -> line.startsWith("data:") && line.contains(vm.id().toString()))
              .findFirst();
      assertThat(first).isPresent();
    }
  }

  @Test
  void streamsChangesMadeAfterConnecting() throws Exception {
    // One VM exists first, so the stream has an event to send and its headers arrive.
    create();
    var request =
        HttpRequest.newBuilder(URI.create(base() + "/events"))
            .header("Accept", "text/event-stream")
            .build();
    try (var lines = http.send(request, BodyHandlers.ofLines()).body()) {
      var later = create();
      var seen =
          lines
              .filter(line -> line.startsWith("data:") && line.contains(later.id().toString()))
              .findFirst();
      assertThat(seen).isPresent();
    }
  }

  @Test
  void setsAndRemovesASystemVariable() throws Exception {
    var vm = create();
    var path = "/" + vm.id() + "/environment/USER_TIMEZONE";

    assertThat(send("PUT", path, "{\"value\":\"Europe/Sofia\"}").statusCode()).isEqualTo(204);
    assertThat(send("DELETE", path, null).statusCode()).isEqualTo(204);
    assertThat(send("PUT", path, "{}").statusCode()).isEqualTo(400);
    assertThat(send("PUT", "/" + vm.id() + "/environment/1BAD", "{\"value\":\"x\"}").statusCode())
        .isEqualTo(400);
    assertThat(
            send("PUT", "/" + vm.id() + "/environment/OPENCODE_X", "{\"value\":\"x\"}")
                .statusCode())
        .isEqualTo(409);
    assertThat(
            send("PUT", "/" + UUID.randomUUID() + "/environment/A", "{\"value\":\"x\"}")
                .statusCode())
        .isEqualTo(404);
  }

  @Test
  void givesEachVmItsOwnFirewallThatStartsClosed() throws Exception {
    var vm = create();
    var body =
        HETZNER.createBodies.stream()
            .filter(c -> c.path("labels").path("vm-id").asString().equals(vm.id().toString()))
            .findFirst()
            .orElseThrow();
    var created = body.path("firewalls").get(0).path("firewall").asLong();
    assertThat(HETZNER.firewalls.get(created).path("labels").path("vm-id").asString())
        .isEqualTo(vm.id().toString());

    var read = send("GET", "/" + vm.id() + "/firewall", null);
    assertThat(read.statusCode()).isEqualTo(200);
    assertThat(read.body()).isEqualTo("{\"rules\":[],\"applicationStatus\":\"cloud\"}");
  }

  @Test
  void replacesTheRulesAndAnswersThemAsKept() throws Exception {
    var vm = create();

    var set =
        send(
            "PUT",
            "/" + vm.id() + "/firewall",
            "{\"rules\":[{\"protocol\":\"TCP\",\"port\":\"8080\",\"sourceIps\":[]},"
                + "{\"protocol\":\"icmp\",\"sourceIps\":[\"192.0.2.7\"]}]}");

    assertThat(set.statusCode()).isEqualTo(200);
    var expected =
        "{\"rules\":[{\"protocol\":\"tcp\",\"port\":\"8080\","
            + "\"sourceIps\":[\"0.0.0.0/0\",\"::/0\"],\"description\":null},"
            + "{\"protocol\":\"icmp\",\"port\":null,"
            + "\"sourceIps\":[\"192.0.2.7/32\"],\"description\":null}],\"applicationStatus\":\"cloud\"}";
    assertThat(set.body()).isEqualTo(expected);
    assertThat(send("GET", "/" + vm.id() + "/firewall", null).body()).isEqualTo(expected);
  }

  @Test
  void refusesARuleHetznerWouldRefuse() throws Exception {
    var vm = create();

    var noPort = send("PUT", "/" + vm.id() + "/firewall", "{\"rules\":[{\"protocol\":\"tcp\"}]}");
    var hostBits =
        send(
            "PUT",
            "/" + vm.id() + "/firewall",
            "{\"rules\":[{\"protocol\":\"udp\",\"port\":\"53\","
                + "\"sourceIps\":[\"10.0.0.1/8\"]}]}");
    var missing = send("GET", "/" + UUID.randomUUID() + "/firewall", null);

    assertThat(noPort.statusCode()).isEqualTo(400);
    assertThat(hostBits.statusCode()).isEqualTo(400);
    assertThat(hostBits.body()).contains("host bits");
    assertThat(missing.statusCode()).isEqualTo(404);
  }

  private VmDto create() throws Exception {
    var response =
        send(
            "POST",
            "",
            "{\"workspaceId\":\"" + UUID.randomUUID() + "\",\"userId\":\"" + USER + KEY + "}");
    return JSON.readValue(response.body(), VmDto.class);
  }

  private HttpResponse<String> send(String method, String path, String body) throws Exception {
    var request =
        HttpRequest.newBuilder(URI.create(base() + path))
            .header("Content-Type", "application/json")
            .method(method, body == null ? BodyPublishers.noBody() : BodyPublishers.ofString(body))
            .build();
    return http.send(request, BodyHandlers.ofString());
  }

  private String base() {
    return "http://localhost:" + port + "/api/v1/vms";
  }
}
