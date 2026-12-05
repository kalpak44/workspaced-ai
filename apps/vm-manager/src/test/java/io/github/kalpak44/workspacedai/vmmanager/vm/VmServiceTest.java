package io.github.kalpak44.workspacedai.vmmanager.vm;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.kalpak44.workspacedai.vmmanager.MutableClock;
import io.github.kalpak44.workspacedai.vmmanager.agent.AgentHub;
import io.github.kalpak44.workspacedai.vmmanager.hetzner.BootImage;
import io.github.kalpak44.workspacedai.vmmanager.hetzner.FakeHetznerClient;
import io.github.kalpak44.workspacedai.vmmanager.hetzner.HetznerException;
import io.github.kalpak44.workspacedai.vmmanager.hetzner.HetznerProperties;
import java.math.BigDecimal;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * The service on its own: an in-memory store, Hetzner kept in memory too, a hand-moved clock, and
 * the events it publishes.
 */
class VmServiceTest {

  final MutableClock clock = new MutableClock(Instant.parse("2026-11-14T10:00:00Z"));
  final List<Object> published = new ArrayList<>();
  static final HetznerProperties HETZNER_PROPERTIES =
      new HetznerProperties(
          "t0ken",
          URI.create("http://unused"),
          "nbg1",
          "ubuntu-24.04",
          List.of("ops"),
          Duration.ofSeconds(1),
          null,
          List.of());

  final FakeHetznerClient hetzner = new FakeHetznerClient();

  {
    hetzner.types =
        List.of(
            VmOptionServiceTest.type("cx23", "6.59", "nbg1"),
            VmOptionServiceTest.type("cx33", "10.19", "nbg1"),
            VmOptionServiceTest.soldOut(VmOptionServiceTest.type("cpx22", "23.39", "nbg1")),
            VmOptionServiceTest.type("ccx63", "1024.19", "nbg1"));
  }

  final VmRepository vms = new InMemoryVmRepository();
  final InMemorySecretStore secrets = new InMemorySecretStore();
  final List<UUID> bootstrapped = new ArrayList<>();
  final List<UUID> revoked = new ArrayList<>();
  RuntimeException agentHubFailure;
  final AgentHub agentHub =
      new AgentHub() {
        @Override
        public Optional<String> bootstrap(UUID vmId) {
          if (agentHubFailure != null) {
            throw agentHubFailure;
          }
          bootstrapped.add(vmId);
          return Optional.of("#cloud-config for " + vmId);
        }

        @Override
        public void revoke(UUID vmId) {
          revoked.add(vmId);
        }
      };
  boolean inventoryLoaded = true;
  final VmService service =
      new VmService(
          vms,
          new VmOptionService(
              new VmProperties(List.of("cx23", "cx33"), new BigDecimal("60")),
              HETZNER_PROPERTIES,
              hetzner,
              clock),
          hetzner,
          HETZNER_PROPERTIES,
          () -> inventoryLoaded,
          new VmSecretService(vms, secrets),
          new VmFirewallService(
              vms,
              hetzner,
              () -> inventoryLoaded,
              clock,
              new InMemoryVmFirewallRepository(),
              new InMemoryVmReportRepository()),
          new NoLoginSshKey(hetzner),
          agentHub,
          new InJvmWorkspaceLock(),
          published::add,
          clock);

  final UUID workspace = UUID.randomUUID();
  final UUID user = UUID.randomUUID();
  static final String KEY = "sk-or-v1-test";
  static final Map<String, String> ENV =
      Map.of("OPENROUTER_BASE_URL", "https://openrouter.ai/api/v1", "OPENCODE_PASSWORD", "pw");

  @Test
  void createsAHetznerServerLabelledWithItsWorkspaceAndUser() {
    var vm = service.create(workspace, user, null, KEY, ENV).vm();

    var spec = hetzner.created.getFirst();
    assertThat(spec.name()).isEqualTo("vm-" + vm.id());
    assertThat(spec.serverType()).isEqualTo("cx23");
    assertThat(spec.location()).isEqualTo("nbg1");
    assertThat(spec.image()).isEqualTo("ubuntu-24.04");
    assertThat(spec.sshKeys()).containsExactly("ops");
    assertThat(spec.labels())
        .containsExactlyInAnyOrderEntriesOf(
            Map.of(
                "managed-by", "workspaced-ai-vm-manager",
                "vm-id", vm.id().toString(),
                "workspace-id", workspace.toString(),
                "user-id", user.toString()));
    assertThat(vm.userId()).isEqualTo(user);
  }

  @Test
  void keepsWhatHetznerAssignedAndPublishesIt() {
    var created = service.create(workspace, user, "cx33", KEY, ENV);

    assertThat(created.isNew()).isTrue();
    var vm = created.vm();
    var server = hetzner.servers.values().iterator().next();
    assertThat(vm.serverId()).isEqualTo(server.id());
    assertThat(vm.ipv4()).isEqualTo(server.ipv4());
    assertThat(vm.ipv6()).isEqualTo(server.ipv6());
    assertThat(vm.workspaceId()).isEqualTo(workspace);
    assertThat(vm.serverType()).isEqualTo("cx33");
    assertThat(vm.status()).isEqualTo(VmStatus.PROVISIONING);
    assertThat(vm.createdAt()).isEqualTo(clock.instant());
    assertThat(published).containsExactly(new VmEvent.Changed(vm));
  }

  @Test
  void givesAWorkspaceOneServerAndPublishesNothingTheSecondTime() {
    var first = service.create(workspace, user, "cx33", KEY, ENV).vm();
    published.clear();

    var again = service.create(workspace, user, "cx23", KEY, ENV);

    assertThat(again.isNew()).isFalse();
    assertThat(again.vm()).isEqualTo(first);
    assertThat(hetzner.created).hasSize(1);
    assertThat(published).isEmpty();
  }

  @Test
  void refusesATypeNotOfferedBeforeAskingHetzner() {
    assertThatThrownBy(() -> service.create(workspace, user, "cx53", KEY, ENV))
        .isInstanceOf(ServerTypeNotOfferedException.class)
        .hasMessage("server type cx53 is not offered; choose one of cx23, cx33, cpx22");
    assertThat(hetzner.created).isEmpty();
  }

  @Test
  void refusesATypeSoldOutBeforeAskingHetzner() {
    assertThatThrownBy(() -> service.create(workspace, user, "cpx22", KEY, ENV))
        .isInstanceOf(ServerTypeSoldOutException.class)
        .hasMessage("server type cpx22 is unavailable right now");
    assertThat(hetzner.created).isEmpty();
  }

  @Test
  void reportsATypeThatSoldOutDuringTheCreateAndKeepsNothing() {
    hetzner.createFailure = new HetznerException("Hetzner answered 412 on POST /servers", 412);

    assertThatThrownBy(() -> service.create(workspace, user, null, KEY, ENV))
        .isInstanceOf(ServerTypeSoldOutException.class);
    assertThat(vms.findAll()).isEmpty();
    assertThat(hetzner.firewalls).isEmpty();
  }

  @Test
  void refusesToCreateBeforeTheInventoryIsLoaded() {
    inventoryLoaded = false;

    assertThatThrownBy(() -> service.create(workspace, user, null, KEY, ENV))
        .isInstanceOf(VmInventoryNotLoadedException.class);
    assertThat(hetzner.created).isEmpty();
  }

  @Test
  void keepsNothingWhenHetznerRefuses() {
    hetzner.createFailure = new HetznerException("Hetzner answered 422 on POST /servers");

    assertThatThrownBy(() -> service.create(workspace, user, null, KEY, ENV))
        .isSameAs(hetzner.createFailure);
    assertThat(vms.findAll()).isEmpty();
    assertThat(secrets.entries).isEmpty();
    assertThat(published).isEmpty();
  }

  @Test
  void createsTheServerBehindAFirewallOfItsOwn() {
    var vm = service.create(workspace, user, null, KEY, ENV).vm();

    var firewall = hetzner.firewalls.get(hetzner.created.getFirst().firewall());
    assertThat(firewall.name()).isEqualTo("vm-" + vm.id());
    assertThat(firewall.labels())
        .containsEntry("managed-by", "workspaced-ai-vm-manager")
        .containsEntry("vm-id", vm.id().toString())
        .containsEntry("workspace-id", workspace.toString());
    assertThat(firewall.rules()).isEmpty();
  }

  @Test
  void deletesTheFirewallWhenHetznerRefusesTheServer() {
    hetzner.createFailure = new HetznerException("Hetzner answered 422 on POST /servers");

    assertThatThrownBy(() -> service.create(workspace, user, null, KEY, ENV))
        .isSameAs(hetzner.createFailure);
    assertThat(hetzner.firewalls).isEmpty();
    assertThat(hetzner.deletedFirewalls).hasSize(1);
  }

  @Test
  void putsAServerFromAnImageThatFiltersItselfBehindTheSharedFirewallOnly() {
    hetzner.bootImage = new BootImage("123", true);

    service.create(workspace, user, null, KEY, ENV);

    var spec = hetzner.created.getFirst();
    assertThat(spec.image()).isEqualTo("123");
    var firewall = hetzner.firewalls.get(spec.firewall());
    assertThat(firewall.labels()).containsEntry("role", "shared").doesNotContainKey("vm-id");
    assertThat(firewall.rules()).isEqualTo(VmFirewallService.OPEN);
  }

  @Test
  void neverDeletesTheSharedFirewallWhenHetznerRefusesTheServer() {
    hetzner.bootImage = new BootImage("123", true);
    hetzner.createFailure = new HetznerException("Hetzner answered 422 on POST /servers");

    assertThatThrownBy(() -> service.create(workspace, user, null, KEY, ENV))
        .isSameAs(hetzner.createFailure);
    assertThat(hetzner.firewalls).hasSize(1);
    assertThat(hetzner.deletedFirewalls).isEmpty();
  }

  @Test
  void keepsTheKeyAsTheSystemSecretBeforeAskingHetzner() {
    var vm = service.create(workspace, user, null, KEY, ENV).vm();

    assertThat(secrets.entries.get(vm.id())).containsExactly(Map.entry("OPENROUTER_API_KEY", KEY));
  }

  @Test
  void keepsTheEnvironmentApartFromTheSecretsWithoutTheKey() {
    var env = new HashMap<>(ENV);
    env.put("OPENROUTER_API_KEY", "another");

    var vm = service.create(workspace, user, null, KEY, env).vm();

    assertThat(secrets.system).containsEntry(vm.id(), ENV);
    assertThat(secrets.entries.get(vm.id())).containsExactly(Map.entry("OPENROUTER_API_KEY", KEY));
  }

  @Test
  void forgetsTheKeyAndAsksHetznerForNothingWhenTheEnvironmentCannotBeKept() {
    secrets.systemWriteFailure = new IllegalStateException("Vault answered 500");

    assertThatThrownBy(() -> service.create(workspace, user, null, KEY, ENV))
        .isSameAs(secrets.systemWriteFailure);
    assertThat(hetzner.created).isEmpty();
    assertThat(secrets.entries).isEmpty();
    assertThat(vms.findAll()).isEmpty();
  }

  @Test
  void asksHetznerForNothingWhenVaultRefuses() {
    secrets.failure = new IllegalStateException("Vault answered 500");

    assertThatThrownBy(() -> service.create(workspace, user, null, KEY, ENV))
        .isSameAs(secrets.failure);
    assertThat(hetzner.created).isEmpty();
    assertThat(vms.findAll()).isEmpty();
  }

  @Test
  void bootsTheServerWithItsEnrollmentCloudConfig() {
    var vm = service.create(workspace, user, null, KEY, ENV).vm();

    assertThat(bootstrapped).containsExactly(vm.id());
    assertThat(hetzner.created.getFirst().userData()).isEqualTo("#cloud-config for " + vm.id());
  }

  @Test
  void createsNothingAndForgetsTheKeyWhenTheAgentHubFails() {
    agentHubFailure = new IllegalStateException("agent hub answered 500");

    assertThatThrownBy(() -> service.create(workspace, user, null, KEY, ENV))
        .isSameAs(agentHubFailure);
    assertThat(hetzner.created).isEmpty();
    assertThat(secrets.entries).isEmpty();
    assertThat(vms.findAll()).isEmpty();
  }

  @Test
  void revokesTheAgentWhenHetznerRefuses() {
    hetzner.createFailure = new HetznerException("Hetzner answered 422 on POST /servers");

    assertThatThrownBy(() -> service.create(workspace, user, null, KEY, ENV))
        .isSameAs(hetzner.createFailure);
    assertThat(revoked).containsExactlyElementsOf(bootstrapped);
  }

  @Test
  void revokesItsAgentWithIt() {
    var vm = service.create(workspace, user, null, KEY, ENV).vm();

    service.delete(vm.id());

    assertThat(revoked).containsExactly(vm.id());
  }

  @Test
  void deletesItsSecretsWithIt() {
    var vm = service.create(workspace, user, null, KEY, ENV).vm();

    service.delete(vm.id());

    assertThat(secrets.entries).doesNotContainKey(vm.id());
    assertThat(secrets.system).doesNotContainKey(vm.id());
  }

  @Test
  void keepsTheVmWhenItsSecretsCouldNotBeDeleted() {
    var vm = service.create(workspace, user, null, KEY, ENV).vm();
    secrets.failure = new IllegalStateException("Vault answered 500");
    var entityId = vm.id();

    assertThatThrownBy(() -> service.delete(entityId)).isSameAs(secrets.failure);
    assertThat(service.get(vm.id())).isEqualTo(vm);

    secrets.failure = null;
    service.delete(vm.id());
    assertThat(vms.findAll()).isEmpty();
  }

  @Test
  void listsOldestFirstAndByWorkspace() {
    var a = service.create(UUID.randomUUID(), user, null, KEY, ENV).vm();
    clock.advance(Duration.ofSeconds(1));
    var b = service.create(workspace, user, null, KEY, ENV).vm();

    assertThat(service.list(Optional.empty())).containsExactly(a, b);
    assertThat(service.list(Optional.of(workspace))).containsExactly(b);
  }

  @Test
  void followsReadyRestartAndHeartbeatOnTheClock() {
    var vm = service.create(workspace, user, null, KEY, ENV).vm();

    clock.advance(Duration.ofMinutes(1));
    var ready = service.ready(vm.id());
    assertThat(ready.status()).isEqualTo(VmStatus.READY);
    assertThat(ready.lastSeenAt()).isEqualTo(clock.instant());

    var restarting = service.restart(vm.id());
    assertThat(restarting.status()).isEqualTo(VmStatus.RESTARTING);
    assertThat(restarting.lastSeenAt()).isEqualTo(ready.lastSeenAt());

    clock.advance(Duration.ofMinutes(1));
    var beat = service.heartbeat(vm.id());
    assertThat(beat.status()).isEqualTo(VmStatus.RESTARTING);
    assertThat(beat.lastSeenAt()).isEqualTo(clock.instant());
    assertThat(published).last().isEqualTo(new VmEvent.Changed(beat));
  }

  @Test
  void tracksTheStartupStepUntilTheVmIsReady() {
    var vm = service.create(workspace, user, null, KEY, ENV).vm();
    assertThat(vm.startupStep()).isEqualTo(VmStartupStep.BOOTING);

    service.progress(vm.id(), VmStartupStep.HARNESS_INSTALL);
    assertThat(service.get(vm.id()).startupStep()).isEqualTo(VmStartupStep.HARNESS_INSTALL);
    assertThat(published).last().isEqualTo(new VmEvent.Changed(service.get(vm.id())));

    assertThat(service.ready(vm.id()).startupStep()).isNull();
    // A report landing after the ready is not a start.
    var events = published.size();
    service.progress(vm.id(), VmStartupStep.PROFILE_CHECK);
    assertThat(service.get(vm.id()).startupStep()).isNull();
    assertThat(published).hasSize(events);

    assertThat(service.restart(vm.id()).startupStep()).isEqualTo(VmStartupStep.RESTARTING);
    service.progress(vm.id(), VmStartupStep.SUPERVISOR_CHECK);
    assertThat(service.get(vm.id()).startupStep()).isEqualTo(VmStartupStep.SUPERVISOR_CHECK);
  }

  @Test
  void aSupervisorThatReportsNoStepsStillEndsTheBootAndTakesUpARestart() {
    var vm = service.create(workspace, user, null, KEY, ENV).vm();
    service.supervisorSeen(vm.id(), false);
    assertThat(service.get(vm.id()).startupStep()).isEqualTo(VmStartupStep.SUPERVISOR_CHECK);
    // Contact never moves a step the supervisor reported back to the start.
    service.progress(vm.id(), VmStartupStep.HARNESS_INSTALL);
    service.supervisorSeen(vm.id(), true);
    assertThat(service.get(vm.id()).startupStep()).isEqualTo(VmStartupStep.HARNESS_INSTALL);

    service.ready(vm.id());
    service.restart(vm.id());
    // A heartbeat is no sign of the restart: the supervisor kept running through it.
    service.supervisorSeen(vm.id(), false);
    assertThat(service.get(vm.id()).startupStep()).isEqualTo(VmStartupStep.RESTARTING);
    service.supervisorSeen(vm.id(), true);
    assertThat(service.get(vm.id()).startupStep()).isEqualTo(VmStartupStep.SUPERVISOR_CHECK);
  }

  @Test
  void stopsTheServerKeepingTheVmUntilItIsStartedAgain() {
    var vm = service.create(workspace, user, null, KEY, ENV).vm();
    service.ready(vm.id());

    var stopped = service.stop(vm.id());
    service.stop(vm.id());

    assertThat(stopped.status()).isEqualTo(VmStatus.STOPPED);
    assertThat(published).last().isEqualTo(new VmEvent.Changed(stopped));
    // Neither a late ready nor a restart wakes it.
    assertThat(service.ready(vm.id()).status()).isEqualTo(VmStatus.STOPPED);
    assertThat(service.restart(vm.id()).status()).isEqualTo(VmStatus.STOPPED);

    var started = service.start(vm.id());
    service.start(vm.id());

    assertThat(started.status()).isEqualTo(VmStatus.PROVISIONING);
    assertThat(hetzner.powerActions)
        .containsExactly("shutdown " + vm.serverId(), "poweron " + vm.serverId());
    assertThat(service.ready(vm.id()).status()).isEqualTo(VmStatus.READY);
    assertThat(hetzner.deleted).isEmpty();
  }

  @Test
  void keepsTheVmRunningWhenHetznerRefusesTheShutdown() {
    var vm = service.create(workspace, user, null, KEY, ENV).vm();
    service.ready(vm.id());
    hetzner.failure = new HetznerException("Hetzner answered 503 on POST /servers/1/actions");
    var entityId2 = vm.id();

    assertThatThrownBy(() -> service.stop(entityId2)).isSameAs(hetzner.failure);
    assertThat(service.get(vm.id()).status()).isEqualTo(VmStatus.READY);
  }

  @Test
  void deletesTheServerThenTheVm() {
    var vm = service.create(workspace, user, null, KEY, ENV).vm();

    service.delete(vm.id());

    assertThat(hetzner.deleted).containsExactly(vm.serverId());
    assertThat(published).last().isEqualTo(new VmEvent.Deleted(vm.id()));
    var entityId3 = vm.id();
    assertThatThrownBy(() -> service.get(entityId3)).isInstanceOf(VmNotFoundException.class);
  }

  @Test
  void keepsTheVmWhenItsServerCouldNotBeDeleted() {
    var vm = service.create(workspace, user, null, KEY, ENV).vm();
    hetzner.failure = new HetznerException("Hetzner answered 503 on DELETE /servers/1");
    var entityId4 = vm.id();

    assertThatThrownBy(() -> service.delete(entityId4)).isSameAs(hetzner.failure);
    assertThat(service.get(vm.id())).isEqualTo(vm);
  }

  @Test
  void answersNotFoundForEveryChangeToAnUnknownVm() {
    var id = UUID.randomUUID();
    assertThatThrownBy(() -> service.get(id)).isInstanceOf(VmNotFoundException.class);
    assertThatThrownBy(() -> service.delete(id)).isInstanceOf(VmNotFoundException.class);
    assertThatThrownBy(() -> service.ready(id)).isInstanceOf(VmNotFoundException.class);
    assertThatThrownBy(() -> service.restart(id)).isInstanceOf(VmNotFoundException.class);
    assertThatThrownBy(() -> service.stop(id)).isInstanceOf(VmNotFoundException.class);
    assertThatThrownBy(() -> service.start(id)).isInstanceOf(VmNotFoundException.class);
    assertThatThrownBy(() -> service.heartbeat(id)).isInstanceOf(VmNotFoundException.class);
    assertThat(hetzner.deleted).isEmpty();
    assertThat(published).isEmpty();
  }
}
