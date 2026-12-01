package io.github.kalpak44.workspacedai.agenthub.events;

import java.time.Instant;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface VmEventRepository extends JpaRepository<VmEventEntity, String> {
  @Modifying
  @Query("DELETE FROM VmEventEntity e WHERE e.processedAt < :cutoff")
  int deleteProcessedBefore(@Param("cutoff") Instant cutoff);

  // JPQL cannot express PostgreSQL's atomic insert with ON CONFLICT.
  @Modifying
  @Query(
      value =
          """
      INSERT INTO vm_event (id, vm_id, type, payload, received_at)
      VALUES (:id, :vmId, :type, CAST(:payload AS jsonb), :receivedAt)
      ON CONFLICT (id) DO NOTHING
      """,
      nativeQuery = true)
  int insert(
      @Param("id") String id,
      @Param("vmId") UUID vmId,
      @Param("type") String type,
      @Param("payload") String payload,
      @Param("receivedAt") Instant receivedAt);

  // PostgreSQL jsonb equality ignores object key order; JPQL cannot cast a JSON string to jsonb.
  @Query(
      value =
          """
      SELECT count(*) > 0 FROM vm_event
      WHERE id = :id AND vm_id = :vmId AND type = :type AND payload = CAST(:payload AS jsonb)
      """,
      nativeQuery = true)
  boolean matches(
      @Param("id") String id,
      @Param("vmId") UUID vmId,
      @Param("type") String type,
      @Param("payload") String payload);

  // NOTIFY is PostgreSQL-specific; delivery waits for the insert transaction's commit.
  @Query(value = "SELECT COUNT(*) FROM pg_notify('vm_event', :id)", nativeQuery = true)
  long notifyStored(@Param("id") String id);
}
