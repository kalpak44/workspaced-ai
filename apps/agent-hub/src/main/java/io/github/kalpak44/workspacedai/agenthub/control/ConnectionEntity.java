package io.github.kalpak44.workspacedai.agenthub.control;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.UUID;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

/** A row of the API's {@code vm_connection} table: the current control connection owner. */
@Entity
@Table(name = "vm_connection")
public class ConnectionEntity {
  @Id
  @Column(name = "vm_id")
  private UUID vmId;

  @Column(name = "pod", nullable = false, columnDefinition = "text")
  private String pod;

  @Column(name = "connected_at", nullable = false)
  private Instant connectedAt;

  @Column(name = "supervisor_version", columnDefinition = "text")
  private String supervisorVersion;

  @JdbcTypeCode(SqlTypes.ARRAY)
  @Column(name = "capabilities", nullable = false, columnDefinition = "text[]")
  private String[] capabilities;

  @Column(name = "harness_events_v1", nullable = false)
  private boolean harnessEventsV1;

  protected ConnectionEntity() {
    // For JPA.
  }

  ConnectionEntity(UUID vmId, String pod, Instant connectedAt) {
    this.vmId = vmId;
    this.pod = pod;
    this.connectedAt = connectedAt;
    this.capabilities = new String[0];
  }

  public UUID getVmId() {
    return vmId;
  }

  public String getPod() {
    return pod;
  }

  public Instant getConnectedAt() {
    return connectedAt;
  }

  public String getSupervisorVersion() {
    return supervisorVersion;
  }

  public boolean supportsHarnessEvents() {
    return harnessEventsV1;
  }

  public String[] getCapabilities() {
    return capabilities;
  }
}
