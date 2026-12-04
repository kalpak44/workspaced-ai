package io.github.kalpak44.workspacedai.vmmanager.vm;

import io.github.kalpak44.workspacedai.vmmanager.agent.AgentHub;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/** Reads external configuration before entering the store's short database transactions. */
@Service
public class DesiredStateService {
  private static final Logger LOG = LoggerFactory.getLogger(DesiredStateService.class);
  private static final Set<String> SECRET_NAMES =
      Set.of("OPENROUTER_API_KEY", "OPENAI_API_KEY", "DEEPSEEK_API_KEY");
  private final StateProperties features;
  private final DesiredStateStore store;
  private final SecretStore secrets;
  private final HarnessProperties harness;
  private final VmRepository vms;
  private final VmDnsService dns;
  private final AgentHub hub;
  private final Clock clock;
  private final MeterRegistry meters;
  private final StateConvergenceMetrics convergence;
  private final ApplicationEventPublisher events;
  private final ProviderBindingService bindings;
  private final VmFirewallService firewalls;

  DesiredStateService(
      StateProperties features,
      DesiredStateStore store,
      SecretStore secrets,
      HarnessProperties harness,
      VmRepository vms,
      VmDnsService dns,
      AgentHub hub,
      Clock clock,
      MeterRegistry meters,
      StateConvergenceMetrics convergence,
      ApplicationEventPublisher events,
      ProviderBindingService bindings,
      VmFirewallService firewalls) {
    this.features = features;
    this.store = store;
    this.secrets = secrets;
    this.harness = harness;
    this.vms = vms;
    this.dns = dns;
    this.hub = hub;
    this.clock = clock;
    this.meters = meters;
    this.convergence = convergence;
    this.events = events;
    this.bindings = bindings;
    this.firewalls = firewalls;
  }

  public Vm status(Vm vm) {
    return features.stateV1() ? store.status(vm) : vm;
  }

  public boolean negotiated(UUID id) {
    return features.stateV1() && store.negotiated(id);
  }

  public DesiredState observe(UUID id, long revision, boolean hello, boolean selected) {
    if (!features.stateV1()) return null;
    if (!selected) {
      store.unselect(id);
      return null;
    }
    var before = store.current(id).map(DesiredState::revision).orElse(0L);
    var document = synchronize(id, false);
    var desired =
        store.observe(id, revision, hello, before != document.revision(), clock.instant());
    publishStatus(id);
    return desired;
  }

  public void restart(UUID id) {
    var binding = bindings.receipt(id).revision();
    var document = synchronize(id, true);
    // Its harness starts after this revision, so with this binding or a newer one.
    if (binding != null) bindings.restarted(id, binding, document.revision());
    push(id, document);
  }

  @EventListener
  public void changed(DesiredStateChanged event) {
    if (negotiated(event.vmId())) {
      push(event.vmId(), synchronize(event.vmId(), false));
      publishStatus(event.vmId());
    }
  }

  private DesiredState synchronize(UUID id, boolean restart) {
    if (!harness.isConfigured()) throw new HarnessNotConfiguredException();
    var vm = vms.findById(id).orElseThrow(() -> new VmNotFoundException(id));
    var current = store.current(id).orElse(null);
    Configuration configuration;
    try {
      configuration = configuration(vm);
    } catch (RuntimeException e) {
      if (current == null) throw e;
      LOG.warn(
          "Using persisted desired configuration for VM {} ({})", id, e.getClass().getSimpleName());
      var previous = current.harness();
      configuration =
          new Configuration(
              new DesiredState.Harness(harness.image().strip(), previous.environment(), 0),
              current.firewall());
    }
    return store.synchronize(id, configuration.harness(), configuration.firewall(), restart);
  }

  private record Configuration(DesiredState.Harness harness, DesiredState.Firewall firewall) {}

  private Configuration configuration(Vm vm) {
    var id = vm.id();
    // SYSTEM holds nonsecret settings plus the legacy password; never read user secret values.
    var environment = new HashMap<>(secrets.read(id, SecretStore.Entry.SYSTEM));
    environment
        .keySet()
        .removeIf(name -> name.startsWith("OPENCODE_") || SECRET_NAMES.contains(name));
    dns.hostname(id).ifPresent(name -> environment.put(HarnessService.HOSTNAME_VARIABLE, name));
    if (vm.ipv4() != null) environment.put(HarnessService.ADDRESS_VARIABLE, vm.ipv4());
    // None ever set leaves the VM's own rules alone rather than closing every port.
    var firewall =
        firewalls
            .stored(id)
            .map(
                rules ->
                    new DesiredState.Firewall(
                        rules.stream()
                            .map(r -> new DesiredState.Rule(r.protocol(), r.port(), r.sourceIps()))
                            .toList()))
            .orElse(null);
    return new Configuration(
        new DesiredState.Harness(harness.image().strip(), Map.copyOf(environment), 0), firewall);
  }

  private void push(UUID id, DesiredState document) {
    if (!store.pushed(id, document.revision(), clock.instant())) return;
    try {
      hub.desiredState(id, document);
    } catch (RuntimeException e) {
      // The persisted snapshot is repaired on a later heartbeat or hello.
      LOG.warn("Desired state push failed for VM {} ({})", id, e.getClass().getSimpleName());
    }
  }

  private void publishStatus(UUID id) {
    vms.findById(id).ifPresent(vm -> events.publishEvent(new VmEvent.Changed(status(vm))));
  }

  public String metrics() {
    return convergence.prometheus();
  }

  @Scheduled(fixedDelay = 60000)
  @SchedulerLock(name = "state-convergence-alert", lockAtLeastFor = "PT50S")
  public void alert() {
    if (features.stateV1() && store.stalled(clock.instant().minusSeconds(300)))
      LOG.warn("Desired state convergence has been pending for more than five minutes");
  }

  public void applied(UUID id, long revision, String result) {
    if (!features.stateV1()) return;
    var duration = store.applied(id, revision, "ok".equals(result), clock.instant());
    if (duration != null) convergence.record(duration);
    if ("failed".equals(result)) meters.counter("workspaced.state.apply.failures").increment();
    // A booted VM sends no ready report on this path; an applied current revision means its
    // harness passed the health check, or the VM would stay PROVISIONING for ever.
    if ("ok".equals(result)
        && store.negotiated(id)
        && store.current(id).map(DesiredState::revision).orElse(0L) == revision) {
      vms.update(
          id,
          vm ->
              vm.status() == VmStatus.PROVISIONING ? vm.seen(VmStatus.READY, clock.instant()) : vm);
      // Nor does it report its provider binding ready.
      bindings.applied(id, revision);
    }
    publishStatus(id);
  }
}
