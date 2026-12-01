package io.github.kalpak44.workspacedai.vmmanager.secrets;

import jakarta.persistence.LockModeType;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

interface VmSecretStateRepository extends JpaRepository<VmSecretState, UUID> {
  // JPQL cannot express PostgreSQL's conflict-safe insert.
  @Modifying
  @Query(
      value = "INSERT INTO vm_manager.vm_secret_state(vm_id) VALUES (:id) ON CONFLICT DO NOTHING",
      nativeQuery = true)
  void rememberCapability(@Param("id") UUID id);

  @Lock(LockModeType.PESSIMISTIC_WRITE)
  @Query("SELECT s FROM VmSecretState s WHERE s.vmId = :id")
  Optional<VmSecretState> findLockedById(@Param("id") UUID id);
}
