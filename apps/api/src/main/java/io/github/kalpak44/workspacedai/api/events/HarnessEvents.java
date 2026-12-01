package io.github.kalpak44.workspacedai.api.events;

import io.github.kalpak44.workspacedai.api.ClusterLocks;
import io.github.kalpak44.workspacedai.api.auth.AiUsage;
import io.github.kalpak44.workspacedai.api.auth.ProviderBindings;
import io.github.kalpak44.workspacedai.api.session.WorkspaceSessionRepository;
import java.util.UUID;
import org.springframework.stereotype.Component;

/** Notifications trigger trusted reads; event payloads never activate providers or supply usage. */
@Component
class HarnessEvents {
  private final AiUsage usage;
  private final ProviderBindings bindings;
  private final WorkspaceSessionRepository sessions;
  private final ClusterLocks locks;

  HarnessEvents(
      AiUsage usage,
      ProviderBindings bindings,
      WorkspaceSessionRepository sessions,
      ClusterLocks locks) {
    this.usage = usage;
    this.bindings = bindings;
    this.sessions = sessions;
    this.locks = locks;
  }

  void completion(UUID workspace, String harnessSession) {
    // Harness-created sessions without a dispatch have no attributable usage.
    sessions
        .findByWorkspaceIdAndHarnessSessionId(workspace, harnessSession)
        .ifPresent(
            session -> locks.run("ai-usage-" + session.getId(), () -> usage.collect(session)));
  }

  void profile(UUID workspace) {
    bindings.reconcile(workspace);
  }
}
