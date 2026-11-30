package io.github.kalpak44.workspacedai.api.auth;

import io.github.kalpak44.workspacedai.api.session.WorkspaceSessionEntity;
import io.github.kalpak44.workspacedai.api.workspace.WorkspaceEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.UUID;
import org.hibernate.annotations.CreationTimestamp;
import org.hibernate.annotations.SourceType;

/** Durable credential snapshot; attribution survives connector and workspace deletion. */
@Entity
@Table(name = "ai_dispatch")
class AiDispatchEntity {
  @Id private UUID id;

  @Column(nullable = false)
  private UUID ownerId;

  @Column(nullable = false)
  private UUID workspaceId;

  @Column(nullable = false)
  private UUID sessionId;

  @Column private UUID connectorId;

  @Column(nullable = false, length = 100)
  private String provider;

  @Column(nullable = false, length = 100)
  private String anchor;

  @Column(nullable = false)
  private boolean afterAnchor;

  @Column(nullable = false)
  private boolean accepted;

  @Column(nullable = false)
  private boolean closed;

  @Column(nullable = false)
  private long providerRevision;

  @CreationTimestamp(source = SourceType.DB)
  @Column(nullable = false)
  private Instant createdAt;

  protected AiDispatchEntity() {}

  AiDispatchEntity(
      UUID id,
      WorkspaceEntity workspace,
      WorkspaceSessionEntity session,
      String anchor,
      boolean after) {
    this.id = id;
    ownerId = workspace.getOwnerId();
    workspaceId = workspace.getId();
    sessionId = session.getId();
    connectorId = workspace.getAiConnectorId();
    provider = workspace.getModelProvider();
    this.anchor = anchor;
    afterAnchor = after;
    accepted = !after;
    providerRevision = workspace.getProviderChange().revision;
  }
}
