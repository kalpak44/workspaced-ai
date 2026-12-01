package io.github.kalpak44.workspacedai.api.secret;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "workspace_secret_operation")
class SecretOperation {
  @Id
  @Column(name = "workspace_id")
  private UUID workspaceId;

  @Column(name = "token")
  private UUID token;

  @Column(name = "expires_at")
  private Instant expiresAt;

  protected SecretOperation() {
    /* For JPA. */
  }

  SecretOperation(UUID workspaceId) {
    this.workspaceId = workspaceId;
  }

  public UUID getWorkspaceId() {
    return workspaceId;
  }

  boolean active(Instant now) {
    return expiresAt != null && expiresAt.isAfter(now);
  }

  boolean owned(UUID owner) {
    return owner.equals(token);
  }

  void acquire(UUID owner, Instant expiry) {
    token = owner;
    expiresAt = expiry;
  }

  void release() {
    token = null;
    expiresAt = null;
  }
}
