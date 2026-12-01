package io.github.kalpak44.workspacedai.api.events;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface VmEventRepository extends JpaRepository<VmEventEntity, String> {
  // JPQL cannot express SKIP LOCKED; the fixed lease fences handlers after this transaction ends.
  @Query(
      value =
          """
      SELECT * FROM vm_event
      WHERE processed_at IS NULL AND id > :after
        AND (type IN ('event.firewall.request', 'event.files.changed', 'event.services.status', 'event.task.due')
          OR (:harnessEvents AND type IN ('event.harness.completion', 'event.harness.profile')))
      ORDER BY id LIMIT 1 FOR UPDATE SKIP LOCKED
      """,
      nativeQuery = true)
  Optional<VmEventEntity> claimNext(
      @Param("after") String after, @Param("harnessEvents") boolean harnessEvents);

  default Optional<VmEventEntity> claimNext(String after) {
    return claimNext(after, false);
  }

  // JPQL cannot extract JSONB fields; processed rows also fence different event ids across
  // replicas.
  @Query(
      value =
          """
      SELECT EXISTS (SELECT 1 FROM vm_event
      WHERE vm_id = :vm AND type = 'event.task.due' AND processed_at IS NOT NULL
        AND payload->>'task' = :task AND CAST(payload->>'minute' AS timestamptz) = :minute)
      """,
      nativeQuery = true)
  boolean taskProcessed(
      @Param("vm") UUID vm, @Param("task") String task, @Param("minute") Instant minute);

  // JSONB extraction needs PostgreSQL; an older pending run must finish before another id runs.
  @Query(
      value =
          """
      SELECT EXISTS (SELECT 1 FROM vm_event
      WHERE vm_id = :vm AND type = 'event.task.due' AND processed_at IS NULL
        AND payload->>'task' = :task AND CAST(payload->>'minute' AS timestamptz) = :minute
        AND (received_at < :received OR (received_at = :received AND id < :id)))
      """,
      nativeQuery = true)
  boolean taskPendingBefore(
      @Param("vm") UUID vm,
      @Param("task") String task,
      @Param("minute") Instant minute,
      @Param("received") Instant received,
      @Param("id") String id);

  // PostgreSQL NOTIFY fans a committed refresh out to browsers on every API replica.
  @Query(
      value = "SELECT COUNT(*) FROM pg_notify('workspace_files_changed', :payload)",
      nativeQuery = true)
  long notifyFilesChanged(@Param("payload") String payload);
}
