package io.github.kalpak44.workspacedai.agenthub.agent;

import io.github.kalpak44.workspacedai.agenthub.control.ConnectionRepository;
import java.time.Clock;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Keeps the agent tables in the API's PostgreSQL database, which creates them in its migrations.
 *
 * <p>Every update and delete goes through a row locked first, so a row a concurrent transaction
 * deleted is skipped rather than failing the flush or being inserted again.
 */
@Repository
@Transactional
class JpaAgentStore implements AgentStore {

  private final EnrollmentTokenRepository tokens;
  private final AgentRepository agents;
  private final Clock clock;
  private final AgentRequestNonceRepository nonces;
  private final ConnectionRepository connections;

  JpaAgentStore(
      EnrollmentTokenRepository tokens,
      AgentRepository agents,
      Clock clock,
      AgentRequestNonceRepository nonces,
      ConnectionRepository connections) {
    this.tokens = tokens;
    this.agents = agents;
    this.clock = clock;
    this.nonces = nonces;
    this.connections = connections;
  }

  /**
   * Two first tokens for one VM both find no row to lock, so one insert fails on the key; {@link
   * EnrollmentService#issue} runs again and then replaces the winner's row.
   */
  @Override
  public void saveToken(EnrollmentToken token) {
    var entity =
        tokens
            .findLockedByVmId(token.vmId())
            .orElseGet(() -> new EnrollmentTokenEntity(token.vmId()));
    entity.replace(token, clock.instant());
    tokens.saveAndFlush(entity);
  }

  @Override
  public Optional<EnrollmentToken> lockToken(UUID vmId) {
    return tokens.findLockedByVmId(vmId).map(EnrollmentTokenEntity::toToken);
  }

  @Override
  public void deleteToken(UUID vmId) {
    tokens.findLockedByVmId(vmId).ifPresent(tokens::delete);
  }

  @Override
  @Transactional(readOnly = true)
  public boolean isEnrolled(UUID vmId) {
    return agents.existsById(vmId);
  }

  // Only a transaction holding the VM's token lock calls this, so no second agent can be
  // inserted between the check and the insert.
  @Override
  public boolean saveAgent(UUID vmId, byte[] publicKey, Instant enrolledAt) {
    if (agents.existsById(vmId)) {
      return false;
    }
    agents.save(new AgentEntity(vmId, publicKey, enrolledAt));
    return true;
  }

  @Override
  @Transactional(readOnly = true)
  public Optional<byte[]> publicKey(UUID vmId) {
    return agents.findById(vmId).map(AgentEntity::getPublicKey);
  }

  @Override
  public void touch(UUID vmId, Instant seenAt) {
    agents.findLockedByVmId(vmId).ifPresent(agent -> agent.seen(seenAt));
  }

  @Override
  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public boolean claimNonce(UUID vmId, String nonce, Instant expiresAt) {
    return nonces.claim(vmId + ":" + nonce, expiresAt) == 1;
  }

  // Keep a safety margin beyond the complete acceptance window, including future timestamps.
  @Scheduled(fixedDelay = 60000, initialDelay = 60000)
  public void pruneNonces() {
    nonces.deleteExpired(clock.instant().minusSeconds(60));
  }

  @Override
  public void delete(UUID vmId) {
    deleteToken(vmId);
    var agent = agents.findLockedByVmId(vmId);
    // Invalidate ownership in the same transaction, even if the same key is soon re-enrolled.
    connections.deleteByVmId(vmId);
    agent.ifPresent(agents::delete);
  }
}
