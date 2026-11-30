package io.github.kalpak44.workspacedai.agenthub.agent;

import java.time.Instant;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;
import org.springframework.data.repository.query.Param;

interface AgentRequestNonceRepository extends Repository<AgentRequestNonce, String> {
  @Modifying
  @Query(
      value =
          "INSERT INTO agent_request_nonce(id,expires_at) VALUES (:id,:expires) ON CONFLICT (id) DO NOTHING",
      nativeQuery = true)
  int claim(@Param("id") String id, @Param("expires") Instant expiresAt);

  @Modifying
  @Query("DELETE FROM AgentRequestNonce n WHERE n.expiresAt < :cutoff")
  int deleteExpired(@Param("cutoff") Instant cutoff);
}
