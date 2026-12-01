package io.github.kalpak44.workspacedai.agenthub.control;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface ConnectionRepository extends JpaRepository<ConnectionEntity, UUID> {
  // JPQL cannot express PostgreSQL's atomic ON CONFLICT upsert with a database-clock fence.
  @Modifying
  @Query(
      value =
          """
          INSERT INTO vm_connection (vm_id, pod, connected_at)
          VALUES (:vmId, :pod, clock_timestamp())
          ON CONFLICT (vm_id) DO UPDATE SET pod = excluded.pod,
            connected_at = greatest(excluded.connected_at, vm_connection.connected_at + interval '1 microsecond'),
            supervisor_version = null, capabilities = '{}', harness_events_v1 = false
          """,
      nativeQuery = true)
  int claim(@Param("vmId") UUID vmId, @Param("pod") String pod);

  @Query("SELECT c.connectedAt FROM ConnectionEntity c WHERE c.vmId = :vmId")
  Instant connectedAt(@Param("vmId") UUID vmId);

  @Modifying
  @Query(
      """
      UPDATE ConnectionEntity c SET c.supervisorVersion = :version, c.capabilities = :capabilities
      WHERE c.vmId = :vmId AND c.pod = :pod AND c.connectedAt = :connectedAt
      """)
  int hello(
      @Param("vmId") UUID vmId,
      @Param("pod") String pod,
      @Param("connectedAt") Instant connectedAt,
      @Param("version") String version,
      @Param("capabilities") String[] capabilities);

  @Modifying
  @Query(
      """
      UPDATE ConnectionEntity c SET c.harnessEventsV1 = :enabled
      WHERE c.vmId = :vmId AND c.pod = :pod AND c.connectedAt = :connectedAt
      """)
  int harnessEvents(
      @Param("vmId") UUID vmId,
      @Param("pod") String pod,
      @Param("connectedAt") Instant connectedAt,
      @Param("enabled") boolean enabled);

  @Query(
      """
      SELECT count(c) > 0 FROM ConnectionEntity c, AgentEntity a
      WHERE c.vmId = a.vmId AND c.vmId = :vmId AND c.pod = :pod
        AND c.connectedAt = :connectedAt AND a.publicKey = :publicKey
      """)
  boolean isCurrent(
      @Param("vmId") UUID vmId,
      @Param("pod") String pod,
      @Param("connectedAt") Instant connectedAt,
      @Param("publicKey") byte[] publicKey);

  interface LiveConnection {
    UUID getVmId();

    Instant getConnectedAt();

    byte[] getPublicKey();
  }

  @Query(
      """
      SELECT c.vmId AS vmId, c.connectedAt AS connectedAt, a.publicKey AS publicKey
      FROM ConnectionEntity c, AgentEntity a WHERE c.vmId = a.vmId AND c.pod = :pod
      """)
  List<LiveConnection> findLiveByPod(@Param("pod") String pod);

  @Modifying
  @Query(
      """
      DELETE FROM ConnectionEntity c
      WHERE c.vmId = :vmId AND c.pod = :pod AND c.connectedAt = :connectedAt
      """)
  int removeOwned(
      @Param("vmId") UUID vmId,
      @Param("pod") String pod,
      @Param("connectedAt") Instant connectedAt);

  @Modifying
  @Query("DELETE FROM ConnectionEntity c WHERE c.pod = :pod")
  int deleteByPod(@Param("pod") String pod);

  @Modifying
  @Query("DELETE FROM ConnectionEntity c WHERE c.vmId = :vmId")
  int deleteByVmId(@Param("vmId") UUID vmId);
}
