package io.github.kalpak44.workspacedai.api.auth;

import java.util.List;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

/** Atomic, idempotent writes keep attribution fixed when histories are collected again. */
interface AiUsageRepository extends JpaRepository<AiDispatchEntity, UUID> {
  @Transactional
  @Modifying
  @Query(value = "UPDATE ai_dispatch SET accepted=true WHERE id=:id", nativeQuery = true)
  void accept(@Param("id") UUID id);

  @Query(
      value =
          """
      SELECT id,provider,anchor,after_anchor AS afterAnchor,accepted
      FROM ai_dispatch WHERE session_id=:session ORDER BY created_at,id
      """,
      nativeQuery = true)
  List<AiUsageRepositoryDispatch> dispatches(@Param("session") UUID session);

  @Transactional
  @Modifying
  @Query(
      value =
          """
      INSERT INTO ai_step_attribution(session_id,message_id,dispatch_id)
      SELECT :session,:message,id FROM ai_dispatch WHERE id=:dispatch AND NOT closed
      ON CONFLICT (session_id,message_id) DO NOTHING
      """,
      nativeQuery = true)
  void attribute(
      @Param("session") UUID session,
      @Param("message") String message,
      @Param("dispatch") UUID dispatch);

  @Transactional
  @Modifying
  @Query(
      value =
          """
      INSERT INTO ai_usage(session_id,message_id,dispatch_id,model,completed_at,input_tokens,output_tokens,reasoning_tokens,cache_read_tokens,cache_write_tokens)
      SELECT a.session_id,a.message_id,a.dispatch_id,:#{#sample.model},:#{#sample.completed},:#{#sample.tokens.input},:#{#sample.tokens.output},:#{#sample.tokens.reasoning},:#{#sample.tokens.cacheRead},:#{#sample.tokens.cacheWrite}
      FROM ai_step_attribution a JOIN ai_dispatch d ON d.id=a.dispatch_id
      WHERE a.session_id=:session AND a.message_id=:message AND d.provider=:provider
      ON CONFLICT (session_id,message_id) DO NOTHING
      """,
      nativeQuery = true)
  void measure(
      @Param("sample") AiUsageRepositoryMeasurement sample,
      @Param("session") UUID session,
      @Param("message") String message,
      @Param("provider") String provider);

  @Transactional
  @Modifying
  @Query(
      value = "UPDATE ai_dispatch SET closed=true WHERE workspace_id=:workspace",
      nativeQuery = true)
  void close(@Param("workspace") UUID workspace);

  @Query(value = "SELECT DISTINCT session_id FROM ai_dispatch", nativeQuery = true)
  List<UUID> sessionIds();

  @Query(
      value =
          """
      SELECT d.workspace_id,coalesce(w.name,'Deleted workspace'),d.connector_id,d.provider,u.model,count(*),
        sum(u.input_tokens),sum(u.output_tokens),sum(u.reasoning_tokens),sum(u.cache_read_tokens),sum(u.cache_write_tokens)
      FROM ai_usage u JOIN ai_dispatch d ON d.id=u.dispatch_id
      LEFT JOIN workspace w ON w.id=d.workspace_id AND w.owner_id=d.owner_id WHERE d.owner_id=:owner
      GROUP BY d.workspace_id,d.connector_id,d.provider,u.model,w.name
      ORDER BY d.workspace_id,d.connector_id,d.provider,u.model
      """,
      nativeQuery = true)
  List<AiUsageTotal> totals(@Param("owner") UUID owner);
}
