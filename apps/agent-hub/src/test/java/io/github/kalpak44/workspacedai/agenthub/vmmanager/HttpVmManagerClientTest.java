package io.github.kalpak44.workspacedai.agenthub.vmmanager;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.kalpak44.workspacedai.agenthub.AgentHubProperties;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

class HttpVmManagerClientTest {

  final FakeVmManager fake = new FakeVmManager();
  final UUID vm = UUID.randomUUID();

  HttpVmManagerClient client(URI url) {
    var properties =
        new AgentHubProperties(
            url,
            Duration.ofMinutes(30),
            Duration.ofSeconds(60),
            Duration.ofSeconds(2),
            Duration.ofSeconds(10),
            64,
            Duration.ofMinutes(1));
    return new HttpVmManagerClient(
        properties, HttpClient.newHttpClient(), JsonMapper.builder().build());
  }

  @AfterEach
  void stop() {
    fake.close();
  }

  @Test
  void recordsSecretCapabilityThroughTheManagerAndPropagatesFailures() {
    var client = client(fake.url());
    client.rememberSecretCapability(vm);
    assertThat(fake.secretCapabilities).contains(vm);
    assertThat(fake.reports).containsExactly("secret-ownership/capability " + vm);
    assertThat(fake.bodies).isEmpty();
    fake.status = 503;
    assertThatThrownBy(() -> client.rememberSecretCapability(UUID.randomUUID()))
        .isInstanceOf(VmManagerException.Unavailable.class);
    fake.status = 404;
    assertThatThrownBy(() -> client.rememberSecretCapability(vm))
        .isInstanceOf(VmNotFoundException.class);
  }

  @Test
  void relaysStateObservationsAndApplicationResults() {
    fake.body = "{\"revision\":1}";
    var client = client(fake.url());
    assertThat(client.observeState(vm, 0, true, true).path("revision").asLong()).isEqualTo(1);
    client.stateApplied(vm, 1, "failed");
    var json = JsonMapper.builder().build();
    assertThat(json.readTree(fake.bodies.getFirst()).path("selected").asBoolean()).isTrue();
    assertThat(json.readTree(fake.bodies.get(1)).path("result").asText()).isEqualTo("failed");
    fake.body = "";
    assertThat(client.observeState(vm, 1, false, true)).isNull();
  }

  @Test
  void forwardsTheStartupStepAsJson() {
    client(fake.url()).progress(vm, "HARNESS_INSTALL");
    assertThat(fake.reports).containsExactly("progress " + vm);
    assertThat(fake.bodies).containsExactly("{\"step\":\"HARNESS_INSTALL\"}");
  }

  @Test
  void forwardsVersionedReadinessWithoutUsingTheLegacyRoute() {
    client(fake.url()).ready(vm, 42L);
    assertThat(fake.reports).containsExactly("ready-binding " + vm);
    assertThat(fake.bodies).containsExactly("{\"revision\":42}");
  }

  @Test
  void fallsBackToTheLegacyReadinessRouteWithoutARevision() {
    client(fake.url()).ready(vm, null);
    assertThat(fake.reports).containsExactly("ready " + vm);
    assertThat(fake.bodies).isEmpty();
  }

  @Test
  void postsBothReportsAndReadsTheStatusTheHeartbeatAnswers() {
    var client = client(URI.create(fake.url() + "/"));
    client.ready(vm);
    fake.vmStatus = "RESTARTING";
    assertThat(client.heartbeat(vm, null)).isEqualTo(new Heartbeat("RESTARTING", null));
    assertThat(fake.reports).containsExactly("ready " + vm, "heartbeat " + vm);
  }

  @Test
  void passesTheFirewallRulesOnAsTheyCame() {
    fake.firewall = "[{\"protocol\":\"tcp\",\"port\":\"443\"}]";

    var rules = client(fake.url()).heartbeat(vm, null).firewall();

    assertThat(rules.get(0).path("port").asString()).isEqualTo("443");
  }

  @Test
  void sendsTheMemoryReadingAsJson() {
    client(fake.url()).heartbeat(vm, new VmMemory(4096, 1024));
    assertThat(fake.bodies)
        .containsExactly("{\"memory\":{\"totalBytes\":4096,\"availableBytes\":1024}}");
  }

  @Test
  void forwardsSupervisorStatusWithoutMemory() {
    var json = JsonMapper.builder().build();
    var report = json.readTree("{\"installed\":\"old\",\"desired\":\"new\",\"state\":\"failed\"}");
    client(fake.url()).heartbeat(vm, null, report);
    var body = json.readTree(fake.bodies.getFirst());
    assertThat(body.path("supervisor")).isEqualTo(report);
    assertThat(body.has("memory")).isFalse();
  }

  @Test
  void forwardsFirewallConfirmationAlongsideSupervisorAndMemory() {
    var json = JsonMapper.builder().build();
    var report = json.readTree("{\"state\":\"applied\",\"rules\":[]}");
    client(fake.url()).heartbeat(vm, new VmMemory(4096, 1024), null, report);
    var body = json.readTree(fake.bodies.getFirst());
    assertThat(body.path("firewallReport")).isEqualTo(report);
    assertThat(body.path("memory").path("totalBytes").asLong()).isEqualTo(4096);
  }

  @Test
  void passesTheHarnessOnAsItCame() {
    assertThat(new String(client(fake.url()).harness(vm), StandardCharsets.UTF_8))
        .isEqualTo(FakeVmManager.HARNESS);
    assertThat(fake.reports).containsExactly("harness " + vm);
  }

  @Test
  void refusesAHeartbeatAnswerWithoutAStatus() {
    var client = client(fake.url());
    fake.body = "{\"id\":\"x\"}";
    assertThatThrownBy(() -> client.heartbeat(vm, null))
        .isInstanceOf(VmManagerException.class)
        .hasMessageContaining("without a status");
    fake.body = "not json";
    assertThatThrownBy(() -> client.heartbeat(vm, null))
        .isInstanceOf(VmManagerException.class)
        .hasMessageContaining("not JSON");
  }

  @Test
  void tellsAVmItNoLongerHasFromAFailure() {
    var client = client(fake.url());
    fake.gone.add(vm);
    assertThatThrownBy(() -> client.heartbeat(vm, null)).isInstanceOf(VmNotFoundException.class);
    assertThatThrownBy(() -> client.harness(vm)).isInstanceOf(VmNotFoundException.class);
    fake.status = 500;
    assertThatThrownBy(() -> client.ready(vm))
        .isInstanceOf(VmManagerException.class)
        .isNotInstanceOf(VmManagerException.Unavailable.class);
  }

  @Test
  void tellsAnUnavailableVmManagerFromAFailedOne() {
    fake.status = 503;
    var client2 = client(fake.url());
    assertThatThrownBy(() -> client2.harness(vm))
        .isInstanceOf(VmManagerException.Unavailable.class)
        .hasMessageContaining("harness");
  }

  @Test
  void failsWhenItCannotBeReached() {
    var url = fake.url();
    fake.close();
    var client3 = client(url);
    assertThatThrownBy(() -> client3.ready(vm)).isInstanceOf(VmManagerException.class);
  }
}
