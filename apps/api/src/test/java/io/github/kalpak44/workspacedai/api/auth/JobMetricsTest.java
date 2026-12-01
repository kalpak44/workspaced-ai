package io.github.kalpak44.workspacedai.api.auth;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import io.github.kalpak44.workspacedai.api.ClusterLocks;
import io.github.kalpak44.workspacedai.api.JobMetrics;
import io.github.kalpak44.workspacedai.api.firewall.*;
import io.github.kalpak44.workspacedai.api.harness.Harness;
import io.github.kalpak44.workspacedai.api.runtime.WorkspaceRuntime;
import io.github.kalpak44.workspacedai.api.session.*;
import io.github.kalpak44.workspacedai.api.task.*;
import io.github.kalpak44.workspacedai.api.workspace.*;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class JobMetricsTest {
  final SimpleMeterRegistry registry = new SimpleMeterRegistry();
  final JobMetrics metrics = new JobMetrics(registry);
  final WorkspaceRepository workspaces = mock(WorkspaceRepository.class);
  final WorkspaceRuntime runtime = mock(WorkspaceRuntime.class);

  @Test
  void taskPassIncludesUnavailableAndFailedVisits() {
    var failed = UUID.randomUUID();
    when(workspaces.findAllIds()).thenReturn(List.of(failed, UUID.randomUUID()));
    when(runtime.harness(failed)).thenThrow(new IllegalStateException("unavailable"));
    new TaskRunner(
            workspaces, runtime, mock(TaskService.class), mock(SessionService.class), metrics)
        .run();
    recorded("TaskRunner", 2);
  }

  @Test
  void firewallPassCountsOnlyTheOptedInSelection() {
    when(workspaces.findFirewallAgentAllowedIds()).thenReturn(List.of(UUID.randomUUID()));
    new FirewallRequests(
            workspaces, runtime, mock(Harness.class), mock(FirewallService.class), metrics)
        .run();
    recorded("FirewallRequests", 1);
  }

  @Test
  void usageCountsSessionsRatherThanWorkspaces() {
    var usage = mock(AiUsageRepository.class);
    var sessions = mock(WorkspaceSessionRepository.class);
    var ids = List.of(UUID.randomUUID(), UUID.randomUUID());
    when(usage.sessionIds()).thenReturn(ids);
    when(sessions.findAllById(ids))
        .thenReturn(
            List.of(mock(WorkspaceSessionEntity.class), mock(WorkspaceSessionEntity.class)));
    new AiUsage(
            usage,
            workspaces,
            sessions,
            runtime,
            mock(Harness.class),
            mock(ClusterLocks.class),
            metrics)
        .reconcile();
    recorded("AiUsage", 2);
  }

  @Test
  void providerPassCountsInspectedWorkspacesWithoutPendingSwitches() {
    when(workspaces.findAllByDraftFalse())
        .thenReturn(List.of(new WorkspaceEntity(UUID.randomUUID(), "Test", "openrouter", "UTC")));
    var auth = mock(AuthProperties.class);
    when(auth.jwtSecret()).thenReturn("test-signing-key-with-at-least-32-characters");
    new ProviderBindings(
            workspaces,
            mock(Harness.class),
            mock(AiUsage.class),
            mock(AiConnectorRepository.class),
            runtime,
            mock(io.github.kalpak44.workspacedai.api.provider.ApiKeyCheck.class),
            auth,
            mock(org.springframework.transaction.support.TransactionTemplate.class),
            mock(ClusterLocks.class),
            true,
            Duration.ofMinutes(3),
            metrics)
        .reconcile();
    recorded("ProviderBindings", 1);
  }

  @Test
  void failedSelectionStillRecordsAPassWithNoVisits() {
    when(workspaces.findAllIds()).thenThrow(new IllegalStateException("unavailable"));
    var runner =
        new TaskRunner(
            workspaces, runtime, mock(TaskService.class), mock(SessionService.class), metrics);
    assertThatThrownBy(runner::run).isInstanceOf(IllegalStateException.class);
    recorded("TaskRunner", 0);
  }

  @Test
  void emptyPassRecordsZero() {
    new FirewallRequests(
            workspaces, runtime, mock(Harness.class), mock(FirewallService.class), metrics)
        .run();
    recorded("FirewallRequests", 0);
  }

  private void recorded(String job, int visited) {
    assertThat(registry.get("control.plane.job.duration").tag("job", job).timer().count())
        .isEqualTo(1);
    var summary = registry.get("control.plane.job.visited").tag("job", job).summary();
    assertThat(summary.count()).isEqualTo(1);
    assertThat(summary.totalAmount()).isEqualTo(visited);
    assertThat(registry.getMeters()).allSatisfy(m -> assertThat(m.getId().getTags()).hasSize(1));
  }
}
