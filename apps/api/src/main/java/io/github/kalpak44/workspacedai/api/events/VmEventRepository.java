package io.github.kalpak44.workspacedai.api.events;

import java.util.Optional;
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
        AND type IN ('event.firewall.request', 'event.files.changed', 'event.services.status')
      ORDER BY id LIMIT 1 FOR UPDATE SKIP LOCKED
      """,
      nativeQuery = true)
  Optional<VmEventEntity> claimNext(@Param("after") String after);

  // PostgreSQL NOTIFY fans a committed refresh out to browsers on every API replica.
  @Query(
      value = "SELECT COUNT(*) FROM pg_notify('workspace_files_changed', :payload)",
      nativeQuery = true)
  long notifyFilesChanged(@Param("payload") String payload);
}
