package io.github.kalpak44.workspacedai.vmmanager.vm;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.UUID;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

/** A row of the {@code vm_report} table: what one VM last reported with a heartbeat. */
@Entity
@Table(name = "vm_report")
public class VmReportEntity {

  @Id
  @Column(name = "vm_id")
  private UUID vmId;

  @Column(name = "supervisor_installed")
  private String supervisorInstalled;

  @Column(name = "supervisor_desired")
  private String supervisorDesired;

  @Column(name = "supervisor_state")
  private String supervisorState;

  @Column(name = "supervisor_time")
  private Instant supervisorTime;

  @Column(name = "supervisor_failure")
  private String supervisorFailure;

  @Column(name = "memory_total_bytes")
  private Long memoryTotalBytes;

  @Column(name = "memory_available_bytes")
  private Long memoryAvailableBytes;

  @Column(name = "memory_reported_at")
  private Instant memoryReportedAt;

  @Column(name = "firewall_state")
  private String firewallState;

  // The rules as JSON; the store reads and writes them with the app's own mapper.
  @JdbcTypeCode(SqlTypes.JSON)
  @Column(name = "firewall_rules")
  private String firewallRules;

  @Column(name = "firewall_reported_at")
  private Instant firewallReportedAt;

  @Column(name = "restarting_since")
  private Instant restartingSince;

  protected VmReportEntity() {
    // For JPA.
  }

  UUID getVmId() {
    return vmId;
  }

  SupervisorReport supervisor() {
    return supervisorState == null
        ? null
        : new SupervisorReport(
            supervisorInstalled,
            supervisorDesired,
            supervisorState,
            supervisorTime,
            supervisorFailure);
  }

  void supervisor(SupervisorReport report) {
    supervisorInstalled = report.installed();
    supervisorDesired = report.desired();
    supervisorState = report.state();
    supervisorTime = report.time();
    supervisorFailure = report.failure();
  }

  VmMemory memory() {
    return memoryReportedAt == null
        ? null
        : new VmMemory(memoryTotalBytes, memoryAvailableBytes, memoryReportedAt);
  }

  void memory(VmMemory memory) {
    memoryTotalBytes = memory.totalBytes();
    memoryAvailableBytes = memory.availableBytes();
    memoryReportedAt = memory.reportedAt();
  }

  String getFirewallState() {
    return firewallState;
  }

  String getFirewallRules() {
    return firewallRules;
  }

  Instant getFirewallReportedAt() {
    return firewallReportedAt;
  }

  void firewall(String state, String rules, Instant reportedAt) {
    firewallState = state;
    firewallRules = rules;
    firewallReportedAt = reportedAt;
  }

  Instant getRestartingSince() {
    return restartingSince;
  }

  void restartingSince(Instant since) {
    restartingSince = since;
  }
}
