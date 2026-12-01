package io.github.kalpak44.workspacedai.api.secret;

import jakarta.persistence.LockModeType;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

interface SecretOperationRepository extends JpaRepository<SecretOperation, UUID> {
  // JPQL cannot express PostgreSQL's conflict-safe insert.
  @Modifying
  @Query(
      value =
          "INSERT INTO workspace_secret_operation(workspace_id) SELECT id FROM workspace WHERE id = :id ON CONFLICT DO NOTHING",
      nativeQuery = true)
  void prepare(@Param("id") UUID id);

  @Lock(LockModeType.PESSIMISTIC_WRITE)
  @Query("SELECT s FROM SecretOperation s WHERE s.workspaceId = :id")
  Optional<SecretOperation> findLockedById(@Param("id") UUID id);
}
