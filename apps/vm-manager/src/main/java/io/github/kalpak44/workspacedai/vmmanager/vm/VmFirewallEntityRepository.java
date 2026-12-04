package io.github.kalpak44.workspacedai.vmmanager.vm;

import jakarta.persistence.LockModeType;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

interface VmFirewallEntityRepository extends JpaRepository<VmFirewallEntity, UUID> {

  /**
   * Makes the VM's row when the VM exists and has none yet, so two instances saving its first rules
   * at once both succeed; a VM already deleted gets none.
   */
  @Modifying
  @Query(
      value =
          "INSERT INTO vm_firewall (vm_id, rules) SELECT id, CAST(:rules AS jsonb) FROM vm"
              + " WHERE id = :id ON CONFLICT (vm_id) DO NOTHING",
      nativeQuery = true)
  int insertIfAbsent(@Param("id") UUID id, @Param("rules") String rules);

  @Lock(LockModeType.PESSIMISTIC_WRITE)
  Optional<VmFirewallEntity> findLockedByVmId(UUID vmId);
}
