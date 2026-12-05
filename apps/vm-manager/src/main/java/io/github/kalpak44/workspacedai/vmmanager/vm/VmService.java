package io.github.kalpak44.workspacedai.vmmanager.vm;

import io.github.kalpak44.workspacedai.vmmanager.agent.AgentHub;
import io.github.kalpak44.workspacedai.vmmanager.hetzner.CreatedServer;
import io.github.kalpak44.workspacedai.vmmanager.hetzner.HetznerClient;
import io.github.kalpak44.workspacedai.vmmanager.hetzner.HetznerException;
import io.github.kalpak44.workspacedai.vmmanager.hetzner.HetznerProperties;
import io.github.kalpak44.workspacedai.vmmanager.hetzner.ServerSpec;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;

/**
 * Creates VMs as Hetzner servers and follows them. A created VM stays PROVISIONING until something
 * calls {@link #ready}, which the VM itself will do once it boots. Every change is published as a
 * {@link VmEvent}.
 */
@Service
public class VmService {

  private static final Logger log = LoggerFactory.getLogger(VmService.class);

  // What Hetzner answers a create with when it has no capacity for the type.
  private static final int RESOURCE_UNAVAILABLE = 412;

  private final VmRepository vms;
  private final VmOptionService options;
  private final HetznerClient hetzner;
  private final HetznerProperties hetznerProperties;
  private final VmInventory inventory;
  private final VmSecretService secrets;
  private final VmFirewallService firewalls;
  private final NoLoginSshKey noLoginKey;
  private final AgentHub agentHub;
  private final WorkspaceLock creating;
  private final ApplicationEventPublisher events;
  private final Clock clock;
  private final DesiredStateService states;

  public VmService(
      VmRepository vms,
      VmOptionService options,
      HetznerClient hetzner,
      HetznerProperties hetznerProperties,
      VmInventory inventory,
      VmSecretService secrets,
      VmFirewallService firewalls,
      NoLoginSshKey noLoginKey,
      AgentHub agentHub,
      WorkspaceLock creating,
      ApplicationEventPublisher events,
      Clock clock) {
    this(
        vms,
        options,
        hetzner,
        hetznerProperties,
        inventory,
        secrets,
        firewalls,
        noLoginKey,
        agentHub,
        creating,
        events,
        clock,
        null);
  }

  @Autowired
  public VmService(
      VmRepository vms,
      VmOptionService options,
      HetznerClient hetzner,
      HetznerProperties hetznerProperties,
      VmInventory inventory,
      VmSecretService secrets,
      VmFirewallService firewalls,
      NoLoginSshKey noLoginKey,
      AgentHub agentHub,
      WorkspaceLock creating,
      ApplicationEventPublisher events,
      Clock clock,
      DesiredStateService states) {
    this.vms = vms;
    this.options = options;
    this.hetzner = hetzner;
    this.hetznerProperties = hetznerProperties;
    this.inventory = inventory;
    this.secrets = secrets;
    this.firewalls = firewalls;
    this.noLoginKey = noLoginKey;
    this.agentHub = agentHub;
    this.creating = creating;
    this.events = events;
    this.clock = clock;
    this.states = states;
  }

  /** Oldest first; only that workspace's when one is given. */
  public List<Vm> list(Optional<UUID> workspaceId) {
    return workspaceId.map(vms::findByWorkspaceId).orElseGet(vms::findAll).stream()
        .map(this::status)
        .toList();
  }

  public Vm get(UUID id) {
    return status(vms.findById(id).orElseThrow(() -> new VmNotFoundException(id)));
  }

  /**
   * The workspace's VM: a second request for the same workspace returns the first one's, so a retry
   * never creates a second server. Locked by workspace so two concurrent first requests cannot both
   * create one. The OpenRouter key and the harness environment go to Vault before the server is
   * asked for, so a VM never boots without them; nothing is kept when either refuses. A second
   * request's key and environment are ignored.
   *
   * @param userId who owns the workspace
   * @param serverType blank for the default
   * @param openRouterApiKey kept as the VM's system secret
   * @param environment the harness's system environment, kept apart from the user's secrets
   * @throws ServerTypeNotOfferedException when the server type is not one offered
   * @throws VmInventoryNotLoadedException before the VMs already at Hetzner are known
   */
  public Created create(
      UUID workspaceId,
      UUID userId,
      String serverType,
      String openRouterApiKey,
      Map<String, String> environment) {
    // Creates for other workspaces run alongside, so one slow create does not hold every other
    // past the API's timeout.
    return creating.call(
        workspaceId,
        () -> createLocked(workspaceId, userId, serverType, openRouterApiKey, environment));
  }

  private Created createLocked(
      UUID workspaceId,
      UUID userId,
      String serverType,
      String openRouterApiKey,
      Map<String, String> environment) {
    var type =
        serverType == null || serverType.isBlank()
            ? options.defaultServerType()
            : serverType.strip();
    var option =
        options
            .find(type)
            .orElseThrow(
                () ->
                    new ServerTypeNotOfferedException(
                        type, options.list().stream().map(VmOption::serverType).toList()));
    if (!option.available()) {
      throw new ServerTypeSoldOutException(type);
    }
    if (!inventory.isLoaded()) {
      throw new VmInventoryNotLoadedException();
    }
    var existing = vms.findByWorkspaceId(workspaceId);
    if (!existing.isEmpty()) {
      return new Created(existing.getFirst(), false);
    }
    var id = UUID.randomUUID();
    CreatedServer server;
    // Only a firewall made for this VM alone is deleted with a failed create, never a shared one.
    Long ownFirewall = null;
    try {
      secrets.init(id, openRouterApiKey, environment);
      var userData = agentHub.bootstrap(id).orElse(null);
      var image = hetzner.bootImage();
      long firewall;
      if (image.hostFirewall()) {
        firewall = firewalls.sharedFirewallId();
      } else {
        ownFirewall = firewalls.create(id, workspaceId);
        firewall = ownFirewall;
      }
      server =
          hetzner.createServer(
              new ServerSpec(
                  "vm-" + id,
                  type,
                  option.location(),
                  image.image(),
                  sshKeys(),
                  Map.of(
                      HetznerVmInventory.MANAGED_BY, HetznerVmInventory.MANAGER,
                      HetznerVmInventory.VM_ID, id.toString(),
                      HetznerVmInventory.WORKSPACE_ID, workspaceId.toString(),
                      HetznerVmInventory.USER_ID, userId.toString()),
                  userData,
                  firewall));
    } catch (RuntimeException e) {
      forget(id, ownFirewall);
      // Hetzner can sell out between the list and the create.
      if (e instanceof HetznerException failure && failure.status() == RESOURCE_UNAVAILABLE) {
        throw new ServerTypeSoldOutException(type);
      }
      throw e;
    }
    var vm =
        vms.save(
            new Vm(
                id,
                workspaceId,
                userId,
                type,
                server.id(),
                VmStatus.PROVISIONING,
                server.ipv4(),
                server.ipv6(),
                clock.instant(),
                null,
                VmStartupStep.BOOTING));
    events.publishEvent(new VmEvent.Changed(vm));
    return new Created(vm, true);
  }

  /**
   * The server first, then its secrets and its agent: a VM any of them could not be deleted for is
   * kept, so the delete can retry, and a server already gone counts as deleted on the retry. Its
   * firewall is left to {@link VmFirewallService}, since Hetzner refuses it until the server is
   * fully gone.
   */
  public void delete(UUID id) {
    var vm = get(id);
    hetzner.deleteServer(vm.serverId());
    secrets.deleteAll(id);
    agentHub.revoke(id);
    if (!vms.deleteById(id)) {
      throw new VmNotFoundException(id);
    }
    events.publishEvent(new VmEvent.Deleted(id));
  }

  private List<String> sshKeys() {
    var configured = hetznerProperties.sshKeys();
    return configured.isEmpty() ? List.of(Long.toString(noLoginKey.id())) : configured;
  }

  // Best effort: the create has already failed, and that failure is the one to report.
  private void forget(UUID id, Long firewall) {
    try {
      secrets.deleteAll(id);
      agentHub.revoke(id);
      if (firewall != null) {
        hetzner.deleteFirewall(firewall);
      }
    } catch (RuntimeException e) {
      log.error("VM {} failed to create and could not be fully cleaned up", id, e);
    }
  }

  private Vm status(Vm vm) {
    return states == null ? vm : states.status(vm);
  }

  /**
   * A stopped VM has nothing to reboot, so it stays stopped; one already restarting keeps the step
   * its supervisor has reached.
   */
  public Vm restart(UUID id) {
    var current = get(id);
    if (current.status() != VmStatus.STOPPED && states != null && states.negotiated(id)) {
      states.restart(id);
      vms.update(id, vm -> vm.withStartupStep(VmStartupStep.RESTARTING));
      var restarted = get(id);
      events.publishEvent(new VmEvent.Changed(restarted));
      return restarted;
    }
    return change(
        id,
        vm ->
            vm.status() == VmStatus.STOPPED || vm.status() == VmStatus.RESTARTING
                ? vm
                : vm.withStatus(VmStatus.RESTARTING).withStartupStep(VmStartupStep.RESTARTING));
  }

  /**
   * Shuts its server down, keeping its disk, secrets and agent so {@link #start} can bring it back
   * as it was. Stopping one already stopped asks nothing of Hetzner.
   */
  public Vm stop(UUID id) {
    var vm = get(id);
    if (vm.status() == VmStatus.STOPPED) {
      return vm;
    }
    hetzner.shutdownServer(vm.serverId());
    return change(id, stopped -> stopped.withStatus(VmStatus.STOPPED));
  }

  /**
   * Powers a stopped VM's server back on; it is PROVISIONING until it reports ready again. Starting
   * one that is not stopped asks nothing of Hetzner.
   */
  public Vm start(UUID id) {
    var vm = get(id);
    if (vm.status() != VmStatus.STOPPED) {
      return vm;
    }
    hetzner.powerOnServer(vm.serverId());
    return change(
        id,
        started ->
            started.withStatus(VmStatus.PROVISIONING).withStartupStep(VmStartupStep.BOOTING));
  }

  /** A stopped VM's late report leaves it stopped. */
  public Vm ready(UUID id) {
    return change(
        id,
        vm ->
            vm.status() == VmStatus.STOPPED
                ? vm
                : vm.seen(VmStatus.READY, clock.instant()).withStartupStep(null));
  }

  /**
   * Records how far a starting VM has got. A ready or stopped VM keeps what it has: a report that
   * arrives after the VM's ready, or from a harness recovering on its own, must not show as a
   * start.
   */
  public void progress(UUID id, VmStartupStep step) {
    progress(id, step, _ -> true);
  }

  /**
   * The supervisor got in touch, which a supervisor too old to report its steps does as well: a
   * heartbeat ends the boot, and fetching the harness config means it has taken up a restart.
   */
  public void supervisorSeen(UUID id, boolean fetchingHarness) {
    progress(
        id,
        VmStartupStep.SUPERVISOR_CHECK,
        current ->
            current == VmStartupStep.BOOTING
                || (fetchingHarness && current == VmStartupStep.RESTARTING));
  }

  private void progress(UUID id, VmStartupStep step, Predicate<VmStartupStep> from) {
    var moved = new AtomicBoolean();
    var changed =
        vms.update(
                id,
                vm -> {
                  var visible = status(vm).status();
                  if (visible == VmStatus.READY
                      || visible == VmStatus.STOPPED
                      || vm.startupStep() == step
                      || !from.test(vm.startupStep())) {
                    return vm;
                  }
                  moved.set(true);
                  return vm.withStartupStep(step);
                })
            .orElseThrow(() -> new VmNotFoundException(id));
    if (moved.get()) {
      events.publishEvent(new VmEvent.Changed(status(changed)));
    }
  }

  /** Only refreshes when it was last seen; its status stays as it is. */
  public Vm heartbeat(UUID id) {
    return change(id, vm -> vm.seen(vm.status(), clock.instant()));
  }

  private Vm change(UUID id, UnaryOperator<Vm> update) {
    var changed = vms.update(id, update).orElseThrow(() -> new VmNotFoundException(id));
    var visible = status(changed);
    events.publishEvent(new VmEvent.Changed(visible));
    return visible;
  }

  /** The VM, and whether this request is the one that created it. */
  public record Created(Vm vm, boolean isNew) {}
}
