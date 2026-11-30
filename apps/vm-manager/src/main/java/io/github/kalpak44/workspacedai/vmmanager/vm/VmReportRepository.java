package io.github.kalpak44.workspacedai.vmmanager.vm;

import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * What each VM last reported with a heartbeat, shared by every instance: a heartbeat reaches any
 * one of them, and the reading is asked of any other. A VM's reports go when the VM does.
 *
 * @see JpaVmReportRepository
 */
public interface VmReportRepository {

  void saveSupervisor(UUID vmId, SupervisorReport report);

  Map<UUID, SupervisorReport> supervisors();

  void saveMemory(UUID vmId, VmMemory memory);

  Optional<VmMemory> memory(UUID vmId);

  void saveFirewall(UUID vmId, FirewallReport report, Instant reportedAt);

  void clearFirewall(UUID vmId);

  Optional<VmFirewallServiceConfirmation> firewall(UUID vmId);

  /** When the VM was first seen restarting, recording now when it had not been. */
  Instant restarting(UUID vmId, Instant now);

  void clearRestarting(UUID vmId);

  Map<UUID, Instant> restartingSince();
}
