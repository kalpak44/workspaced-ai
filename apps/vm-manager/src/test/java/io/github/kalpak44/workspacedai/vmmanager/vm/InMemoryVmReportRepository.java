package io.github.kalpak44.workspacedai.vmmanager.vm;

import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** Keeps reports in this JVM, for tests of the services above the store. */
public class InMemoryVmReportRepository implements VmReportRepository {

  private final Map<UUID, SupervisorReport> supervisors = new ConcurrentHashMap<>();
  private final Map<UUID, VmMemory> memory = new ConcurrentHashMap<>();
  private final Map<UUID, VmFirewallServiceConfirmation> firewalls = new ConcurrentHashMap<>();
  private final Map<UUID, Instant> restarting = new ConcurrentHashMap<>();

  @Override
  public void saveSupervisor(UUID vmId, SupervisorReport report) {
    supervisors.put(vmId, report);
  }

  @Override
  public Map<UUID, SupervisorReport> supervisors() {
    return Map.copyOf(supervisors);
  }

  @Override
  public void saveMemory(UUID vmId, VmMemory reading) {
    memory.put(vmId, reading);
  }

  @Override
  public Optional<VmMemory> memory(UUID vmId) {
    return Optional.ofNullable(memory.get(vmId));
  }

  @Override
  public void saveFirewall(UUID vmId, FirewallReport report, Instant reportedAt) {
    firewalls.put(vmId, new VmFirewallServiceConfirmation(report, reportedAt));
  }

  @Override
  public void clearFirewall(UUID vmId) {
    firewalls.remove(vmId);
  }

  @Override
  public Optional<VmFirewallServiceConfirmation> firewall(UUID vmId) {
    return Optional.ofNullable(firewalls.get(vmId));
  }

  @Override
  public Instant restarting(UUID vmId, Instant now) {
    return restarting.computeIfAbsent(vmId, _ -> now);
  }

  @Override
  public void clearRestarting(UUID vmId) {
    restarting.remove(vmId);
  }

  @Override
  public Map<UUID, Instant> restartingSince() {
    return Map.copyOf(restarting);
  }

  /** What the database's cascade does when a VM is deleted. */
  void forget(UUID vmId) {
    supervisors.remove(vmId);
    memory.remove(vmId);
    firewalls.remove(vmId);
    restarting.remove(vmId);
  }
}
