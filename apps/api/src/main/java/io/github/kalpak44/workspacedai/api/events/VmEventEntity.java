package io.github.kalpak44.workspacedai.api.events;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.UUID;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;
import tools.jackson.databind.JsonNode;

@Entity
@Table(name = "vm_event")
public class VmEventEntity {
  @Id
  @Column(name = "id", columnDefinition = "text")
  private String id;

  @Column(name = "vm_id", nullable = false, updatable = false)
  private UUID vmId;

  @Column(name = "type", nullable = false, columnDefinition = "text", updatable = false)
  private String type;

  @JdbcTypeCode(SqlTypes.JSON)
  @Column(name = "payload", nullable = false, columnDefinition = "jsonb", updatable = false)
  private JsonNode payload;

  @Column(name = "received_at", nullable = false, updatable = false)
  private Instant receivedAt;

  @Column(name = "processed_at")
  private Instant processedAt;

  protected VmEventEntity() {
    // For JPA.
  }

  VmEventEntity(String id, UUID vmId, String type, JsonNode payload, Instant receivedAt) {
    this.id = id;
    this.vmId = vmId;
    this.type = type;
    this.payload = payload;
    this.receivedAt = receivedAt;
  }

  void processed(Instant at) {
    processedAt = at;
  }

  public String getId() {
    return id;
  }

  public UUID getVmId() {
    return vmId;
  }

  public String getType() {
    return type;
  }

  public JsonNode getPayload() {
    return payload;
  }

  public Instant getReceivedAt() {
    return receivedAt;
  }

  public Instant getProcessedAt() {
    return processedAt;
  }
}
