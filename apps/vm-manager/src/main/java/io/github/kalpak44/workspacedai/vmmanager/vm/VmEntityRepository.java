package io.github.kalpak44.workspacedai.vmmanager.vm;

import jakarta.persistence.LockModeType;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

// The id breaks ties, so two VMs created in the same instant still list in one order.
interface VmEntityRepository extends JpaRepository<VmEntity, UUID> {

  List<VmEntity> findAllByOrderByCreatedAtAscIdAsc();

  List<VmEntity> findByWorkspaceIdOrderByCreatedAtAscIdAsc(UUID workspaceId);

  /** Held until the transaction ends; waits for, and then sees, a concurrent writer's commit. */
  @Lock(LockModeType.PESSIMISTIC_WRITE)
  Optional<VmEntity> findLockedById(UUID id);

  /** Two instances adopting one server both try; the second insert is a no-op, not an error. */
  @Modifying
  @Query(
      value =
          "INSERT INTO vm (id, workspace_id, user_id, server_type, server_id, status, ipv4, ipv6,"
              + " created_at, last_seen_at) VALUES (:id, :workspaceId, :userId, :serverType,"
              + " :serverId, :status, CAST(:ipv4 AS TEXT), CAST(:ipv6 AS TEXT), :createdAt,"
              + " CAST(:lastSeenAt AS TIMESTAMPTZ))"
              + " ON CONFLICT (id) DO NOTHING",
      nativeQuery = true)
  int insertIfAbsent(
      @Param("id") UUID id,
      @Param("workspaceId") UUID workspaceId,
      @Param("userId") UUID userId,
      @Param("serverType") String serverType,
      @Param("serverId") long serverId,
      @Param("status") String status,
      @Param("ipv4") String ipv4,
      @Param("ipv6") String ipv6,
      @Param("createdAt") Instant createdAt,
      @Param("lastSeenAt") Instant lastSeenAt);
}
