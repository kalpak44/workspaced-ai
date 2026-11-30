package io.github.kalpak44.workspacedai.vmmanager.vm;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.kalpak44.workspacedai.vmmanager.MutableClock;
import io.github.kalpak44.workspacedai.vmmanager.agent.AgentHub;
import io.github.kalpak44.workspacedai.vmmanager.hetzner.FakeHetznerClient;
import io.github.kalpak44.workspacedai.vmmanager.hetzner.HetznerException;
import io.github.kalpak44.workspacedai.vmmanager.hetzner.Server;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class HetznerVmInventoryTest {

  final FakeHetznerClient hetzner = new FakeHetznerClient();
  final VmRepository vms = new InMemoryVmRepository();
  final List<Object> published = new ArrayList<>();
  final MutableClock clock = new MutableClock(Instant.parse("2026-11-14T10:00:00Z"));
  final InMemorySecretStore secrets = new InMemorySecretStore();
  final List<UUID> revoked = new ArrayList<>();
  final HetznerVmInventory inventory =
      new HetznerVmInventory(
          hetzner,
          vms,
          new VmSecretService(vms, secrets),
          new AgentHub() {
            @Override
            public Optional<String> bootstrap(UUID vmId) {
              return Optional.empty();
            }

            @Override
            public void revoke(UUID vmId) {
              revoked.add(vmId);
            }
          },
          published::add,
          clock);

  final UUID vmId = UUID.randomUUID();
  final UUID workspaceId = UUID.randomUUID();
  final UUID userId = UUID.randomUUID();
  final Instant created = Instant.parse("2026-11-01T08:00:00Z");

  Server server(long id, Map<String, String> labels) {
    return new Server(
        id, "vm-" + id, "cx33", "203.0.113.7", "2001:db8::1", created, labels, "running");
  }

  Map<String, String> labels(String vm, String workspace) {
    return Map.of(
        "managed-by",
        "workspaced-ai-vm-manager",
        "vm-id",
        vm,
        "workspace-id",
        workspace,
        "user-id",
        userId.toString());
  }

  @Test
  void rebuildsEachVmFromItsServersLabels() {
    hetzner.servers.put(7L, server(7, labels(vmId.toString(), workspaceId.toString())));

    inventory.load();

    assertThat(inventory.isLoaded()).isTrue();
    assertThat(vms.findById(vmId))
        .contains(
            new Vm(
                vmId,
                workspaceId,
                userId,
                "cx33",
                7,
                VmStatus.PROVISIONING,
                "203.0.113.7",
                "2001:db8::1",
                created,
                null));
  }

  @Test
  void knowsAServerThatIsOffAsStopped() {
    var off = server(7, labels(vmId.toString(), workspaceId.toString()));
    hetzner.servers.put(
        7L,
        new Server(
            off.id(),
            off.name(),
            off.serverType(),
            off.ipv4(),
            off.ipv6(),
            off.created(),
            off.labels(),
            Server.OFF));

    inventory.load();

    assertThat(vms.findById(vmId)).get().extracting(Vm::status).isEqualTo(VmStatus.STOPPED);
  }

  @Test
  void skipsServersItDidNotLabelOrCannotRead() {
    hetzner.servers.put(1L, server(1, Map.of("managed-by", "someone-else")));
    hetzner.servers.put(2L, server(2, labels("not-a-uuid", workspaceId.toString())));
    hetzner.servers.put(3L, server(3, labels(vmId.toString(), "not-a-uuid")));

    inventory.load();

    assertThat(inventory.isLoaded()).isTrue();
    assertThat(vms.findAll()).isEmpty();
  }

  @Test
  void neverOverwritesAVmItAlreadyKnows() {
    var known =
        new Vm(
            vmId,
            workspaceId,
            userId,
            "cx23",
            7,
            VmStatus.READY,
            "203.0.113.7",
            null,
            created,
            created);
    vms.save(known);
    hetzner.servers.put(7L, server(7, labels(vmId.toString(), workspaceId.toString())));

    inventory.load();

    assertThat(vms.findById(vmId)).contains(known);
  }

  @Test
  void staysUnloadedAndRetriesWhileHetznerFails() {
    hetzner.failure = new HetznerException("Hetzner answered 503 on GET /servers");
    inventory.loadOnStartup();
    assertThat(inventory.isLoaded()).isFalse();

    hetzner.failure = null;
    hetzner.servers.put(7L, server(7, labels(vmId.toString(), workspaceId.toString())));
    inventory.retryUntilLoaded();

    assertThat(inventory.isLoaded()).isTrue();
    assertThat(vms.findByWorkspaceId(workspaceId)).hasSize(1);
    assertThat(vms.findById(vmId)).isPresent();
  }

  @Test
  void adoptsAServerMadeAfterItLoadedButNotOneBeingDeleted() {
    inventory.load();
    var deleting = server(8, labels(UUID.randomUUID().toString(), workspaceId.toString()));
    hetzner.servers.put(7L, server(7, labels(vmId.toString(), workspaceId.toString())));
    hetzner.servers.put(
        8L,
        new Server(
            deleting.id(),
            deleting.name(),
            deleting.serverType(),
            deleting.ipv4(),
            deleting.ipv6(),
            deleting.created(),
            deleting.labels(),
            Server.DELETING));

    inventory.refresh();

    assertThat(vms.findAll()).extracting(Vm::id).containsExactly(vmId);
  }

  Vm known(long serverId, Instant createdAt, Instant lastSeenAt) {
    return vms.save(
        new Vm(
            UUID.randomUUID(),
            workspaceId,
            userId,
            "cx23",
            serverId,
            VmStatus.READY,
            null,
            null,
            createdAt,
            lastSeenAt));
  }

  @Test
  void dropsAVmWhoseServerIsGoneOnceItHasStoppedReporting() {
    var gone = known(7, created, clock.instant().minus(HetznerVmInventory.SILENT_FOR));
    var kept = known(8, created, null);
    hetzner.servers.put(8L, server(8, labels(kept.id().toString(), workspaceId.toString())));

    inventory.load();

    assertThat(vms.findAll()).extracting(Vm::id).containsExactly(kept.id());
    assertThat(published).containsExactly(new VmEvent.Deleted(gone.id()));
    assertThat(revoked).containsExactly(gone.id());
  }

  @Test
  void keepsAVmStillReportingOrNewerThanTheListing() {
    var reporting = known(7, created, clock.instant());
    var newer = known(8, clock.instant().plusSeconds(1), null);
    hetzner.servers.put(9L, server(9, labels(vmId.toString(), workspaceId.toString())));

    inventory.load();

    assertThat(vms.findAll())
        .extracting(Vm::id)
        .contains(reporting.id(), newer.id(), vmId)
        .hasSize(3);
    assertThat(published).isEmpty();
  }

  @Test
  void keepsEveryVmWhenHetznerListsNoServersAtAll() {
    var vm = known(7, created, null);

    inventory.load();

    assertThat(vms.findAll()).containsExactly(vm);
    assertThat(published).isEmpty();
  }
}
