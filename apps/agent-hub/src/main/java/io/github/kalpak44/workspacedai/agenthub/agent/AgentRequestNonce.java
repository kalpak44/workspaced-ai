package io.github.kalpak44.workspacedai.agenthub.agent;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;

/** A consumed signed nonce, retained until its request can no longer authenticate. */
@Entity
@Table(name = "agent_request_nonce")
class AgentRequestNonce {
  @Id
  @Column(length = 101)
  private String id;

  @Column(nullable = false)
  private Instant expiresAt;

  protected AgentRequestNonce() {}
}
