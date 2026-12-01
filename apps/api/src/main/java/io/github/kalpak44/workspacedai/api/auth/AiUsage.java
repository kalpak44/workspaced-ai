package io.github.kalpak44.workspacedai.api.auth;

import io.github.kalpak44.workspacedai.api.ClusterLocks;
import io.github.kalpak44.workspacedai.api.JobMetrics;
import io.github.kalpak44.workspacedai.api.events.VmWorkspaces;
import io.github.kalpak44.workspacedai.api.harness.*;
import io.github.kalpak44.workspacedai.api.runtime.WorkspaceRuntime;
import io.github.kalpak44.workspacedai.api.session.*;
import io.github.kalpak44.workspacedai.api.workspace.WorkspaceRepository;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.TimeUnit;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/** Immutable dispatch snapshots; only completed, attributable harness steps become measurements. */
@Service
public class AiUsage {
  private final AiUsageRepository usage;
  private final WorkspaceRepository workspaces;
  private final WorkspaceSessionRepository sessions;
  private final WorkspaceRuntime runtime;
  private final Harness harness;
  private final ClusterLocks locks;

  private final JobMetrics metrics;
  private final VmWorkspaces eventWorkspaces;

  public AiUsage(
      AiUsageRepository usage,
      WorkspaceRepository workspaces,
      WorkspaceSessionRepository sessions,
      WorkspaceRuntime runtime,
      Harness harness,
      ClusterLocks locks,
      JobMetrics metrics,
      VmWorkspaces eventWorkspaces) {
    this.metrics = metrics;
    this.eventWorkspaces = eventWorkspaces;
    this.usage = usage;
    this.workspaces = workspaces;
    this.sessions = sessions;
    this.runtime = runtime;
    this.harness = harness;
    this.locks = locks;
  }

  /** Called inside the routing lease, before any prompt/model/form request. */
  public String prompt(WorkspaceSessionEntity session) {
    collect(session);
    var id = UUID.randomUUID();
    String input = "msg_" + id.toString().replace("-", "");
    save(session, id, input, false);
    return input;
  }

  /** Form continuation has no user input ID: fence it after the existing message history. */
  public UUID form(WorkspaceSessionEntity session) {
    var endpoint = runtime.harness(session.getWorkspaceId()).orElseThrow();
    var history = harness.usageHistory(endpoint, session.getHarnessSessionId());
    ingest(session, history);
    if (history.isEmpty()) return null;
    var id = UUID.randomUUID();
    save(session, id, history.getLast().id(), true);
    return id;
  }

  public void acceptForm(UUID dispatch) {
    if (dispatch != null) usage.accept(dispatch);
  }

  private void save(WorkspaceSessionEntity session, UUID id, String anchor, boolean after) {
    var w = workspaces.findById(session.getWorkspaceId()).orElseThrow();
    usage.saveAndFlush(new AiDispatchEntity(id, w, session, anchor, after));
  }

  public void collect(WorkspaceSessionEntity session) {
    runtime
        .harness(session.getWorkspaceId())
        .ifPresent(
            endpoint ->
                ingest(session, harness.usageHistory(endpoint, session.getHarnessSessionId())));
  }

  void ingest(WorkspaceSessionEntity session, List<UsageMessage> history) {
    var dispatches =
        usage.dispatches(session.getId()).stream()
            .map(
                row ->
                    new AiUsageDispatch(
                        row.getId(),
                        row.getProvider(),
                        row.getAnchor(),
                        row.getAfterAnchor(),
                        row.getAccepted()))
            .toList();
    var inputs = new HashMap<String, AiUsageDispatch>();
    var boundaries = new HashMap<String, AiUsageDispatch>();
    for (var d : dispatches) (d.after() ? boundaries : inputs).put(d.anchor(), d);
    AiUsageDispatch active = null;
    for (var m : history) {
      if ("user".equals(m.type())) active = inputs.get(m.id());
      if ("assistant".equals(m.type()) && m.id() != null && m.id().length() <= 100) {
        measure(session.getId(), active, m);
      }
      if (boundaries.containsKey(m.id()))
        active = boundaries.get(m.id()).accepted() ? boundaries.get(m.id()) : null;
    }
  }

  /** Before changing credentials, seal old dispatches against automatic/local resumption. */
  public void fence(UUID workspace) {
    var deadline = Instant.now().plusSeconds(60);
    for (var session : sessions.findAllByWorkspaceIdOrderByCreatedAtAscIdAsc(workspace)) {
      if (Instant.now().isAfter(deadline)) break;
      try {
        collect(session);
      } catch (RuntimeException _) {
        // An unavailable old runtime cannot supply trustworthy new measurements.
      }
    }
    usage.close(workspace);
  }

  /** Independent of browser streams; missed completions are recovered from durable history. */
  @Scheduled(
      fixedDelayString = "${workspaced.ai.usage-collect-ms:30000}",
      initialDelayString = "${workspaced.ai.usage-collect-ms:30000}")
  // Held past the pass, or every instance collects every session in turn as the lock frees.
  @SchedulerLock(
      name = "ai-usage",
      lockAtLeastFor = "${workspaced.ai.usage-lock:PT25S}",
      lockAtMostFor = "PT5M")
  public void reconcile() {
    reconcile(false);
  }

  @Scheduled(fixedDelay = 15, initialDelay = 15, timeUnit = TimeUnit.MINUTES)
  @SchedulerLock(name = "ai-usage-safety", lockAtLeastFor = "PT14M", lockAtMostFor = "PT15M")
  public void reconcileSafety() {
    reconcile(true);
  }

  private void reconcile(boolean safety) {
    var eventDriven = eventWorkspaces.harnessEvents();
    if (safety && eventDriven.isEmpty()) return;
    try (var pass = metrics.start("AiUsage")) {
      for (var session : sessions.findAllById(usage.sessionIds())) {
        if (eventDriven.contains(session.getWorkspaceId()) != safety) continue;
        pass.visit();
        try {
          locks.run("ai-usage-" + session.getId(), () -> collect(session));
        } catch (RuntimeException _) {
          LoggerFactory.getLogger(AiUsage.class)
              .debug("Usage collection deferred for session {}", session.getId());
        }
      }
    }
  }

  /** Owner-only ledger: no collaborator identifiers, prompt contents, or credentials. */
  public List<AiUsageTotal> totals(UUID owner) {
    return usage.totals(owner);
  }

  private void measure(UUID sessionId, AiUsageDispatch active, UsageMessage m) {
    if (active != null && active.provider().equals(m.provider())) {
      usage.attribute(sessionId, m.id(), active.id());
    }
    if (m.model() != null
        && m.model().length() <= 300
        && m.completedAt() != null
        && m.tokens() != null) {
      var t = m.tokens();
      usage.measure(
          new AiUsageRepositoryMeasurement(m.model(), Instant.ofEpochMilli(m.completedAt()), t),
          sessionId,
          m.id(),
          m.provider());
    }
  }
}
