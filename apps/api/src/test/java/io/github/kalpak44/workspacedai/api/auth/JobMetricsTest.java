package io.github.kalpak44.workspacedai.api.auth;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import io.github.kalpak44.workspacedai.api.ClusterLocks;
import io.github.kalpak44.workspacedai.api.JobMetrics;
import io.github.kalpak44.workspacedai.api.WorkspaceJobExecutor;
import io.github.kalpak44.workspacedai.api.compute.ProvisionedVm;
import io.github.kalpak44.workspacedai.api.compute.VmManager;
import io.github.kalpak44.workspacedai.api.events.VmWorkspaces;
import io.github.kalpak44.workspacedai.api.firewall.*;
import io.github.kalpak44.workspacedai.api.harness.Harness;
import io.github.kalpak44.workspacedai.api.provider.ApiKeyCheck;
import io.github.kalpak44.workspacedai.api.runtime.WorkspaceRuntime;
import io.github.kalpak44.workspacedai.api.session.*;
import io.github.kalpak44.workspacedai.api.task.*;
import io.github.kalpak44.workspacedai.api.workspace.*;
import io.github.kalpak44.workspacedai.api.workspace.ReadyWorkspaces;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionTemplate;

class JobMetricsTest {
  final SimpleMeterRegistry registry = new SimpleMeterRegistry();
  final JobMetrics metrics = new JobMetrics(registry);
  final VmManager vmManager = mock(VmManager.class);
  final ReadyWorkspaces readyWorkspaces = new ReadyWorkspaces(vmManager);
  final WorkspaceRepository workspaces = mock(WorkspaceRepository.class);
  final WorkspaceRuntime runtime = mock(WorkspaceRuntime.class);
  final WorkspaceJobExecutor executor = new WorkspaceJobExecutor(2, 10);

  @AfterEach
  void closeExecutor() {
    executor.close();
  }

  @Test
  void taskPassIncludesUnavailableAndFailedVisits() {
    var failed = UUID.randomUUID();
    var ids = List.of(failed, UUID.randomUUID());
    when(workspaces.findAllIds()).thenReturn(ids);
    ready(ids);
    when(runtime.harness(failed)).thenThrow(new IllegalStateException("unavailable"));
    new TaskRunner(
            workspaces,
            readyWorkspaces,
            runtime,
            mock(TaskService.class),
            mock(SessionService.class),
            metrics,
            executor,
            polledWorkspaces())
        .run();
    recorded("TaskRunner", 2);
  }

  @Test
  void firewallPassCountsOnlyTheOptedInSelection() {
    var ids = List.of(UUID.randomUUID());
    when(workspaces.findFirewallAgentAllowedIds()).thenReturn(ids);
    ready(ids);
    new FirewallRequests(
            workspaces,
            readyWorkspaces,
            runtime,
            mock(Harness.class),
            mock(FirewallService.class),
            metrics,
            executor,
            polledWorkspaces())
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
            metrics,
            mock(VmWorkspaces.class))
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
            mock(ApiKeyCheck.class),
            auth,
            mock(TransactionTemplate.class),
            mock(ClusterLocks.class),
            true,
            Duration.ofMinutes(3),
            metrics,
            mock(VmWorkspaces.class))
        .reconcile();
    recorded("ProviderBindings", 1);
  }

  @Test
  void failedSelectionStillRecordsAPassWithNoVisits() {
    when(workspaces.findAllIds()).thenThrow(new IllegalStateException("unavailable"));
    var runner =
        new TaskRunner(
            workspaces,
            readyWorkspaces,
            runtime,
            mock(TaskService.class),
            mock(SessionService.class),
            metrics,
            executor,
            polledWorkspaces());
    assertThatThrownBy(runner::run).isInstanceOf(IllegalStateException.class);
    recorded("TaskRunner", 0);
  }

  @Test
  void emptyPassRecordsZero() {
    new FirewallRequests(
            workspaces,
            readyWorkspaces,
            runtime,
            mock(Harness.class),
            mock(FirewallService.class),
            metrics,
            executor,
            polledWorkspaces())
        .run();
    recorded("FirewallRequests", 0);
  }

  private VmWorkspaces polledWorkspaces() {
    var result = mock(VmWorkspaces.class);
    when(result.polled(anyList())).thenAnswer(call -> call.getArgument(0));
    when(result.polledTasks(anyList())).thenAnswer(call -> call.getArgument(0));
    return result;
  }

  private void ready(List<UUID> ids) {
    when(vmManager.vms())
        .thenReturn(
            ids.stream()
                .map(id -> new ProvisionedVm(UUID.randomUUID(), id, "cx23", "READY"))
                .toList());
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
