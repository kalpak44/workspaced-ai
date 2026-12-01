package io.github.kalpak44.workspacedai.api.events;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.util.Arrays;
import java.util.UUID;
import org.hibernate.annotations.Immutable;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

/** Read-only projection of routing metadata owned by the hub. */
@Entity
@Immutable
@Table(name = "vm_connection")
public class VmConnectionEntity {
  @Id
  @Column(name = "vm_id")
  private UUID vmId;

  @JdbcTypeCode(SqlTypes.ARRAY)
  @Column(name = "capabilities", nullable = false, columnDefinition = "text[]")
  private String[] capabilities;

  @Column(name = "harness_events_v1", nullable = false)
  private boolean harnessEventsV1;

  protected VmConnectionEntity() {
    // For JPA.
  }

  VmConnectionEntity(UUID vmId, String[] capabilities) {
    this.vmId = vmId;
    this.capabilities = capabilities.clone();
  }

  public UUID getVmId() {
    return vmId;
  }

  public boolean supportsTasks() {
    return supportsEvents() && Arrays.asList(capabilities).contains("tasks.v1");
  }

  public boolean supportsHarnessEvents() {
    return harnessEventsV1 && supportsEvents();
  }

  public boolean supportsEvents() {
    return Arrays.asList(capabilities).contains("events.v1");
  }
}
