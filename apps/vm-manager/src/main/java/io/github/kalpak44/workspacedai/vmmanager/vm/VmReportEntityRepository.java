package io.github.kalpak44.workspacedai.vmmanager.vm;

import jakarta.persistence.LockModeType;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

interface VmReportEntityRepository extends JpaRepository<VmReportEntity, UUID> {

  /**
   * Makes the VM's empty row when the VM exists and has none yet. Two instances taking its first
   * heartbeats at once both try, and neither fails; a VM already deleted gets none.
   */
  @Modifying
  @Query(
      value =
          "INSERT INTO vm_report (vm_id) SELECT id FROM vm WHERE id = :id"
              + " ON CONFLICT (vm_id) DO NOTHING",
      nativeQuery = true)
  int insertIfAbsent(@Param("id") UUID id);

  /** Held until the transaction ends; waits for, and then sees, a concurrent writer's commit. */
  @Lock(LockModeType.PESSIMISTIC_WRITE)
  Optional<VmReportEntity> findLockedByVmId(UUID vmId);

  List<VmReportEntity> findBySupervisorStateNotNull();

  List<VmReportEntity> findByRestartingSinceNotNull();
}
