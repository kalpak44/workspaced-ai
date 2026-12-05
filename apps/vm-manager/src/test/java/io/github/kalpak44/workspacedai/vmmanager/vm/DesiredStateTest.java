package io.github.kalpak44.workspacedai.vmmanager.vm;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import io.github.kalpak44.workspacedai.vmmanager.TestDatabase;
import io.github.kalpak44.workspacedai.vmmanager.agent.HttpAgentHub;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.web.server.ResponseStatusException;

@SpringBootTest(
    properties = {"workspaced.features.state-v1=true", "workspaced.harness.image=harness:one"})
@Import(TestDatabase.class)
class DesiredStateTest {
  static final Instant NOW = Instant.parse("2026-12-01T10:00:00Z");
  @Autowired DesiredStateStore store;
  @Autowired DesiredStateRepository rows;
  @Autowired VmRepository vms;
  @Autowired VmService vmsService;
  @Autowired VmSecretService secretService;
  @Autowired DesiredStateService service;
  @Autowired MeterRegistry meters;
  @Autowired ProviderBindingService bindings;
  @MockitoBean SecretStore secrets;
  @MockitoBean HttpAgentHub hub;
  @MockitoBean VmDnsService dns;
  InMemorySecretStore vault;
  Vm vm;

  @BeforeEach
  void setup() {
    vault = new InMemorySecretStore();
    when(secrets.read(any(), any()))
        .thenAnswer(call -> vault.read(call.getArgument(0), call.getArgument(1)));
    when(secrets.update(any(), any(), any()))
        .thenAnswer(
            call -> vault.update(call.getArgument(0), call.getArgument(1), call.getArgument(2)));
    vm =
        vms.save(
            new Vm(
                UUID.randomUUID(),
                UUID.randomUUID(),
                UUID.randomUUID(),
                "cx23",
                7,
                VmStatus.READY,
                "203.0.113.7",
                null,
                NOW,
                NOW));
  }

  DesiredState.Harness harness(String image, String zone) {
    return new DesiredState.Harness(image, Map.of("USER_TIMEZONE", zone), 0);
  }

  @Test
  void persistsMonotonicRevisionsForImageEnvironmentFirewallAndConcurrentRestarts() {
    var h = harness("image:one", "UTC");
    assertThat(store.synchronize(vm.id(), h, null, false).revision()).isEqualTo(1);
    assertThat(store.synchronize(vm.id(), h, null, false).revision()).isEqualTo(1);
    h = harness("image:two", "UTC");
    assertThat(store.synchronize(vm.id(), h, null, false).revision()).isEqualTo(2);
    h = harness("image:two", "Europe/Sofia");
    assertThat(store.synchronize(vm.id(), h, null, false).revision()).isEqualTo(3);
    var firewall =
        new DesiredState.Firewall(
            List.of(new DesiredState.Rule("tcp", "443", List.of("0.0.0.0/0"))));
    assertThat(store.synchronize(vm.id(), h, firewall, false).revision()).isEqualTo(4);
    var current = h;
    var one = CompletableFuture.runAsync(() -> store.synchronize(vm.id(), current, firewall, true));
    var two = CompletableFuture.runAsync(() -> store.synchronize(vm.id(), current, firewall, true));
    CompletableFuture.allOf(one, two).join();
    var saved = store.current(vm.id()).orElseThrow();
    assertThat(saved.revision()).isEqualTo(6);
    assertThat(saved.harness().restartGeneration()).isEqualTo(2);
    assertThat(saved.firewall()).isEqualTo(firewall);
    assertThat(vms.deleteById(vm.id())).isTrue();
    assertThat(rows.findById(vm.id())).isEmpty();
  }

  @Test
  void repairsAfterMoreThanTwoIntervalsAndKeepsFailedRevisionPending() {
    var document = store.synchronize(vm.id(), harness("one", "UTC"), null, false);
    assertThat(store.observe(vm.id(), 0, true, false, NOW)).isEqualTo(document);
    assertThat(store.status(vm).status()).isEqualTo(VmStatus.RESTARTING);
    assertThat(store.observe(vm.id(), 0, false, false, NOW.plusSeconds(60))).isNull();
    assertThat(store.observe(vm.id(), 0, false, false, NOW.plusSeconds(90))).isEqualTo(document);
    assertThat(store.applied(vm.id(), 1, false, NOW.plusSeconds(91))).isNull();
    assertThat(store.status(vm).status()).isEqualTo(VmStatus.RESTARTING);
    assertThat(store.observe(vm.id(), 0, false, false, NOW.plusSeconds(120))).isNull();
    assertThat(store.applied(vm.id(), 1, true, NOW.plusSeconds(125)))
        .isEqualTo(Duration.ofSeconds(125));
    assertThat(store.status(vm).status()).isEqualTo(VmStatus.READY);
    assertThat(store.applied(vm.id(), 1, true, NOW.plusSeconds(130))).isNull();
    assertThat(store.observe(vm.id(), 1, false, false, NOW.plusSeconds(180))).isNull();
    assertThat(store.status(vm.withStatus(VmStatus.STOPPED)).status()).isEqualTo(VmStatus.STOPPED);
    assertThat(store.status(vm.withStatus(VmStatus.PROVISIONING)).status())
        .isEqualTo(VmStatus.PROVISIONING);
    assertThat(store.observe(vm.id(), 0, true, false, NOW.plusSeconds(200))).isEqualTo(document);
    assertThat(store.status(vm).status()).isEqualTo(VmStatus.RESTARTING);
    assertThat(store.applied(vm.id(), 1, true, NOW.plusSeconds(201))).isNull();
    assertThat(store.status(vm).status()).isEqualTo(VmStatus.READY);
    store.unselect(vm.id());
    assertThat(store.status(vm)).isEqualTo(vm);
  }

  @Test
  void rejectsFutureRevisionAndIgnoresSupersededApplication() {
    store.synchronize(vm.id(), harness("one", "UTC"), null, false);
    store.observe(vm.id(), 0, true, false, NOW);
    store.synchronize(vm.id(), harness("two", "UTC"), null, false);
    assertThat(store.pushed(vm.id(), 1, NOW)).isFalse();
    assertThat(store.applied(vm.id(), 1, true, NOW)).isNull();
    assertThat(store.status(vm).status()).isEqualTo(VmStatus.RESTARTING);
    assertThatThrownBy(() -> store.observe(vm.id(), 3, false, false, NOW))
        .isInstanceOf(ResponseStatusException.class);
    assertThatThrownBy(() -> store.applied(vm.id(), 3, true, NOW))
        .isInstanceOf(ResponseStatusException.class);
  }

  @Test
  void pushesNonsecretChangesAndDerivesRestartUntilSuccess() {
    var converged = meters.timer("workspaced.state.convergence").count();
    var failures = meters.counter("workspaced.state.apply.failures").count();
    vault.update(
        vm.id(),
        SecretStore.Entry.SYSTEM,
        _ ->
            Map.of(
                "USER_TIMEZONE",
                "UTC",
                "OPENCODE_SERVER_PASSWORD",
                "password",
                "OPENAI_API_KEY",
                "key"));
    vault.update(vm.id(), SecretStore.Entry.SECRETS, _ -> Map.of("GITHUB_TOKEN", "token"));
    var first = service.observe(vm.id(), 0, true, true);
    assertThat(first.harness().environment())
        .containsEntry("USER_TIMEZONE", "UTC")
        .doesNotContainKeys("OPENCODE_SERVER_PASSWORD", "OPENAI_API_KEY", "GITHUB_TOKEN");
    service.applied(vm.id(), 1, "ok");
    secretService.setSystemVariable(vm.id(), "USER_TIMEZONE", "Europe/Sofia");
    var changed = store.current(vm.id()).orElseThrow();
    assertThat(changed.revision()).isEqualTo(2);
    verify(hub).desiredState(vm.id(), changed);
    assertThat(vmsService.restart(vm.id()).status()).isEqualTo(VmStatus.RESTARTING);
    var restarted = store.current(vm.id()).orElseThrow();
    assertThat(restarted.harness().restartGeneration()).isEqualTo(1);
    assertThat(vms.findById(vm.id()).orElseThrow().status()).isEqualTo(VmStatus.READY);
    service.applied(vm.id(), restarted.revision(), "failed");
    assertThat(vmsService.get(vm.id()).status()).isEqualTo(VmStatus.RESTARTING);
    service.applied(vm.id(), restarted.revision(), "ok");
    service.applied(vm.id(), restarted.revision(), "ok");
    assertThat(vmsService.get(vm.id()).status()).isEqualTo(VmStatus.READY);
    assertThat(meters.get("workspaced.state.convergence").timer().count()).isEqualTo(converged + 2);
    assertThat(meters.get("workspaced.state.apply.failures").counter().count())
        .isEqualTo(failures + 1);
    vms.update(vm.id(), v -> v.withStatus(VmStatus.STOPPED));
    assertThat(vmsService.restart(vm.id()).status()).isEqualTo(VmStatus.STOPPED);
    assertThat(store.current(vm.id()).orElseThrow()).isEqualTo(restarted);
  }

  @Test
  void aBootedVmBecomesReadyOnceItAppliesTheCurrentRevision() {
    vms.update(vm.id(), v -> v.withStatus(VmStatus.PROVISIONING));
    service.observe(vm.id(), 0, true, true);
    service.applied(vm.id(), 1, "failed");
    assertThat(vms.findById(vm.id()).orElseThrow().status()).isEqualTo(VmStatus.PROVISIONING);
    service.restart(vm.id());
    service.applied(vm.id(), 1, "ok");
    assertThat(vmsService.get(vm.id()).status()).isEqualTo(VmStatus.RESTARTING);
    service.applied(vm.id(), 2, "ok");
    assertThat(vmsService.get(vm.id()).status()).isEqualTo(VmStatus.READY);
    vms.update(vm.id(), v -> v.withStatus(VmStatus.STOPPED));
    service.applied(vm.id(), 2, "ok");
    assertThat(vmsService.get(vm.id()).status()).isEqualTo(VmStatus.STOPPED);
  }

  @Test
  void aProviderBindingIsReadyOnceTheRevisionThatRestartedItsHarnessApplies() {
    service.observe(vm.id(), 0, true, true);
    service.applied(vm.id(), 1, "ok");
    bindings.request(vm.id(), 1, "openai-chatgpt", "managed-chatgpt");
    service.applied(vm.id(), 1, "ok");
    assertThat(bindings.receipt(vm.id()).readyRevision()).isNull();
    service.restart(vm.id());
    // A newer binding written before its revision applies needs its own restart.
    bindings.request(vm.id(), 2, "openrouter", "key");
    service.applied(vm.id(), 2, "ok");
    assertThat(bindings.receipt(vm.id()).readyRevision()).isNull();
    service.restart(vm.id());
    service.applied(vm.id(), 2, "ok");
    assertThat(bindings.receipt(vm.id()).readyRevision()).isNull();
    service.applied(vm.id(), 3, "failed");
    assertThat(bindings.receipt(vm.id()).readyRevision()).isNull();
    service.applied(vm.id(), 3, "ok");
    assertThat(bindings.receipt(vm.id())).isEqualTo(new ProviderBindingServiceReceipt(2L, 2L));
  }

  @Test
  void aBindingResentWhileItsHarnessStartsDoesNotRestartItAgain() {
    service.observe(vm.id(), 0, true, true);
    service.applied(vm.id(), 1, "ok");
    bindings.request(vm.id(), 1, "openai-chatgpt", "managed-chatgpt");
    assertThat(bindings.needsRestart(vm.id(), 1)).isTrue();
    service.restart(vm.id());
    var restarted = store.current(vm.id()).orElseThrow();

    // The API re-sends the same binding until it reports ready.
    bindings.request(vm.id(), 1, "openai-chatgpt", "managed-chatgpt");
    assertThat(bindings.needsRestart(vm.id(), 1)).isFalse();
    assertThat(store.current(vm.id()).orElseThrow()).isEqualTo(restarted);

    service.applied(vm.id(), restarted.revision(), "ok");
    assertThat(bindings.receipt(vm.id())).isEqualTo(new ProviderBindingServiceReceipt(1L, 1L));
    assertThat(bindings.needsRestart(vm.id(), 1)).isFalse();
    // A new revision does need one.
    bindings.request(vm.id(), 2, "openrouter", "key");
    assertThat(bindings.needsRestart(vm.id(), 2)).isTrue();
  }

  @Test
  void aFailedPushLeavesTheDocumentDurableForReconnect() {
    service.observe(vm.id(), 0, true, true);
    doThrow(new IllegalStateException("offline")).when(hub).desiredState(any(), any());
    service.restart(vm.id());
    var pending = store.current(vm.id()).orElseThrow();
    assertThat(pending.revision()).isEqualTo(2);
    assertThat(service.observe(vm.id(), 0, true, true)).isEqualTo(pending);
  }
}
