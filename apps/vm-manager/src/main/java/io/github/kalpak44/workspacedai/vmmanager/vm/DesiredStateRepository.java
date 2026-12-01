package io.github.kalpak44.workspacedai.vmmanager.vm;

import jakarta.persistence.LockModeType;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;

interface DesiredStateRepository extends JpaRepository<DesiredStateEntity, UUID> {
  boolean existsByNegotiatedTrueAndBehindSinceBefore(Instant before);

  @Lock(LockModeType.PESSIMISTIC_WRITE)
  Optional<DesiredStateEntity> findLockedByVmId(UUID vmId);
}
