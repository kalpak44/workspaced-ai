package io.github.kalpak44.workspacedai.vmmanager.vm;

import io.github.kalpak44.workspacedai.vmmanager.agent.AgentHub;
import io.github.kalpak44.workspacedai.vmmanager.hetzner.HetznerClient;
import io.github.kalpak44.workspacedai.vmmanager.hetzner.HetznerException;
import io.github.kalpak44.workspacedai.vmmanager.hetzner.Server;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Hetzner is the record of which VMs exist: every server this app creates is labelled with its VM
 * id, workspace id and user id, and each load reconciles the repository with those labels. It
 * adopts a server the repository lacks, such as one whose create timed out after Hetzner made it,
 * and drops a VM whose server is gone, such as one deleted in Hetzner's console. A load that fails
 * is retried every minute until one succeeds, and a loaded one is repeated every ten minutes.
 */
@Component
public class HetznerVmInventory implements VmInventory {

  static final String MANAGED_BY = "managed-by";
  static final String MANAGER = "workspaced-ai-vm-manager";
  static final String VM_ID = "vm-id";
  static final String WORKSPACE_ID = "workspace-id";
  static final String USER_ID = "user-id";

  private static final Logger log = LoggerFactory.getLogger(HetznerVmInventory.class);

  // A VM still heartbeating is alive, whatever one listing says.
  static final Duration SILENT_FOR = Duration.ofMinutes(10);

  private final HetznerClient hetzner;
  private final VmRepository vms;
  private final VmSecretService secrets;
  private final AgentHub agentHub;
  private final ApplicationEventPublisher events;
  private final Clock clock;
  private final AtomicBoolean loaded = new AtomicBoolean();

  public HetznerVmInventory(
      HetznerClient hetzner,
      VmRepository vms,
      VmSecretService secrets,
      AgentHub agentHub,
      ApplicationEventPublisher events,
      Clock clock) {
    this.hetzner = hetzner;
    this.vms = vms;
    this.secrets = secrets;
    this.agentHub = agentHub;
    this.events = events;
    this.clock = clock;
  }

  @Override
  public boolean isLoaded() {
    return loaded.get();
  }

  @EventListener(ApplicationReadyEvent.class)
  void loadOnStartup() {
    load();
  }

  @Scheduled(fixedDelay = 1, initialDelay = 1, timeUnit = TimeUnit.MINUTES)
  void retryUntilLoaded() {
    if (!loaded.get()) {
      load();
    }
  }

  @Scheduled(fixedDelay = 10, initialDelay = 10, timeUnit = TimeUnit.MINUTES)
  @SchedulerLock(name = "vm-inventory-refresh", lockAtLeastFor = "PT9M")
  void refresh() {
    if (loaded.get()) {
      load();
    }
  }

  /** Adds each labelled server not already known; one without readable labels is skipped. */
  synchronized void load() {
    try {
      var listedAt = clock.instant();
      var servers = hetzner.servers(MANAGED_BY + "=" + MANAGER);
      var adopted = 0;
      for (var server : servers) {
        if (adopt(server)) {
          adopted++;
        }
      }
      var dropped = drop(servers, listedAt);
      loaded.set(true);
      log.info(
          "adopted {} and dropped {} VMs against {} labelled Hetzner servers",
          adopted,
          dropped,
          servers.size());
    } catch (HetznerException e) {
      log.warn(
          "could not load VMs from Hetzner, creates are refused until it can: {}", e.getMessage());
    }
  }

  // Status and heartbeats are not kept at Hetzner; the VM reports them again once it is up. Only a
  // server that is off is known as such, since it reports nothing.
  private boolean adopt(Server server) {
    UUID id;
    UUID workspaceId;
    UUID userId;
    try {
      id = UUID.fromString(server.labels().getOrDefault(VM_ID, ""));
      workspaceId = UUID.fromString(server.labels().getOrDefault(WORKSPACE_ID, ""));
      userId = UUID.fromString(server.labels().getOrDefault(USER_ID, ""));
    } catch (IllegalArgumentException _) {
      log.warn(
          "Hetzner server {} lacks a usable vm-id, workspace-id or user-id label; skipping it",
          server.id());
      return false;
    }
    // A server still listed while its delete runs would come back as a VM nobody deletes again.
    if (Server.DELETING.equals(server.status())) {
      return false;
    }
    return vms.insertIfAbsent(
        new Vm(
            id,
            workspaceId,
            userId,
            server.serverType(),
            server.id(),
            Server.OFF.equals(server.status()) ? VmStatus.STOPPED : VmStatus.PROVISIONING,
            server.ipv4(),
            server.ipv6(),
            server.created(),
            null));
  }

  /**
   * Forgets each VM whose server the listing lacks. Only one made before the listing began, since a
   * newer one may simply not have been in it, and only one that has stopped reporting.
   */
  private int drop(List<Server> servers, Instant listedAt) {
    var known = vms.findAll();
    if (servers.isEmpty() && !known.isEmpty()) {
      // Every server gone at once is likelier a bad answer than the truth; drop nothing on it.
      log.warn("Hetzner listed no servers for {} known VMs; keeping them", known.size());
      return 0;
    }
    var listed = servers.stream().map(Server::id).collect(Collectors.toSet());
    var dropped = 0;
    for (var vm : known) {
      if (listed.contains(vm.serverId()) || !vm.createdAt().isBefore(listedAt)) {
        continue;
      }
      // Read again just before the delete, so a heartbeat since the listing keeps the VM.
      var current = vms.findById(vm.id());
      if (current.isEmpty() || reporting(current.get(), listedAt) || !vms.deleteById(vm.id())) {
        continue;
      }
      log.warn("VM {} has no Hetzner server {} any more; dropped it", vm.id(), vm.serverId());
      forget(vm.id());
      events.publishEvent(new VmEvent.Deleted(vm.id()));
      dropped++;
    }
    return dropped;
  }

  private static boolean reporting(Vm vm, Instant listedAt) {
    return vm.lastSeenAt() != null && vm.lastSeenAt().isAfter(listedAt.minus(SILENT_FOR));
  }

  // What a delete would have cleaned up; best effort, since the server is gone either way.
  private void forget(UUID id) {
    try {
      secrets.deleteAll(id);
      agentHub.revoke(id);
    } catch (RuntimeException e) {
      log.warn("VM {} was dropped but its secrets or agent could not be removed", id, e);
    }
  }
}
