package io.github.kalpak44.workspacedai.vmmanager.vm;

import io.github.kalpak44.workspacedai.vmmanager.hetzner.FirewallRule;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

/** Keeps each VM's reports in one row beside it, deleted with the VM by the foreign key. */
@Repository
@Transactional
class JpaVmReportRepository implements VmReportRepository {

  private final VmReportEntityRepository reports;
  private final JsonMapper json;

  JpaVmReportRepository(VmReportEntityRepository reports, JsonMapper json) {
    this.reports = reports;
    this.json = json;
  }

  @Override
  public void saveSupervisor(UUID vmId, SupervisorReport report) {
    change(vmId, row -> row.supervisor(report));
  }

  @Override
  @Transactional(readOnly = true)
  public Map<UUID, SupervisorReport> supervisors() {
    return reports.findBySupervisorStateNotNull().stream()
        .collect(Collectors.toMap(VmReportEntity::getVmId, VmReportEntity::supervisor));
  }

  @Override
  public void saveMemory(UUID vmId, VmMemory memory) {
    change(vmId, row -> row.memory(memory));
  }

  @Override
  @Transactional(readOnly = true)
  public Optional<VmMemory> memory(UUID vmId) {
    return reports.findById(vmId).map(VmReportEntity::memory);
  }

  @Override
  public void saveFirewall(UUID vmId, FirewallReport report, Instant reportedAt) {
    var rules = json.writeValueAsString(report.rules());
    change(vmId, row -> row.firewall(report.state(), rules, reportedAt));
  }

  @Override
  public void clearFirewall(UUID vmId) {
    reports.findLockedByVmId(vmId).ifPresent(row -> row.firewall(null, null, null));
  }

  @Override
  @Transactional(readOnly = true)
  public Optional<VmFirewallServiceConfirmation> firewall(UUID vmId) {
    return reports
        .findById(vmId)
        .filter(row -> row.getFirewallReportedAt() != null)
        .map(
            row ->
                new VmFirewallServiceConfirmation(
                    new FirewallReport(
                        row.getFirewallState(),
                        List.of(json.readValue(row.getFirewallRules(), FirewallRule[].class))),
                    row.getFirewallReportedAt()));
  }

  @Override
  public Instant restarting(UUID vmId, Instant now) {
    reports.insertIfAbsent(vmId);
    return reports
        .findLockedByVmId(vmId)
        .map(
            row -> {
              if (row.getRestartingSince() == null) {
                row.restartingSince(now);
              }
              return row.getRestartingSince();
            })
        .orElse(now);
  }

  @Override
  public void clearRestarting(UUID vmId) {
    reports
        .findLockedByVmId(vmId)
        .filter(row -> row.getRestartingSince() != null)
        .ifPresent(row -> row.restartingSince(null));
  }

  @Override
  @Transactional(readOnly = true)
  public Map<UUID, Instant> restartingSince() {
    return reports.findByRestartingSinceNotNull().stream()
        .collect(Collectors.toMap(VmReportEntity::getVmId, VmReportEntity::getRestartingSince));
  }

  // A VM already deleted has no row and gets none, so a heartbeat racing its delete is dropped.
  private void change(UUID vmId, Consumer<VmReportEntity> update) {
    reports.insertIfAbsent(vmId);
    reports.findLockedByVmId(vmId).ifPresent(update);
  }
}
