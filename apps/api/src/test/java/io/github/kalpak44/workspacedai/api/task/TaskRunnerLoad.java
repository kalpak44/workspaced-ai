package io.github.kalpak44.workspacedai.api.task;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

import io.github.kalpak44.workspacedai.api.JobMetrics;
import io.github.kalpak44.workspacedai.api.WorkspaceJobExecutor;
import io.github.kalpak44.workspacedai.api.compute.ProvisionedVm;
import io.github.kalpak44.workspacedai.api.compute.VmManager;
import io.github.kalpak44.workspacedai.api.events.VmWorkspaces;
import io.github.kalpak44.workspacedai.api.harness.Harness;
import io.github.kalpak44.workspacedai.api.harness.HarnessEndpoint;
import io.github.kalpak44.workspacedai.api.runtime.WorkspaceRuntime;
import io.github.kalpak44.workspacedai.api.session.SessionService;
import io.github.kalpak44.workspacedai.api.workspace.ReadyWorkspaces;
import io.github.kalpak44.workspacedai.api.workspace.WorkspaceRepository;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.net.URI;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** Run explicitly with -Dtest=TaskRunnerLoad; its name keeps it out of the default suite. */
@Tag("load")
class TaskRunnerLoad {

  @Test
  @Timeout(420)
  void comparesSequentialAndBoundedPassesOverTenTimesTheFleet() {
    var workspaces = mock(WorkspaceRepository.class);
    var runtime = mock(WorkspaceRuntime.class);
    var harness = mock(Harness.class);
    var sessions = mock(SessionService.class);
    var endpoint = new HarnessEndpoint(URI.create("http://harness.example.test"), "");
    var ids = IntStream.range(0, 1000).mapToObj(_ -> UUID.randomUUID()).toList();
    when(workspaces.findAllIds()).thenReturn(ids);
    var vmManager = mock(VmManager.class);
    when(vmManager.vms())
        .thenReturn(
            ids.stream()
                .map(id -> new ProvisionedVm(UUID.randomUUID(), id, "cx23", "READY"))
                .toList());
    var readyWorkspaces = new ReadyWorkspaces(vmManager);
    when(runtime.harness(any())).thenReturn(Optional.of(endpoint));
    when(harness.taskFiles(endpoint))
        .thenAnswer(
            _ -> {
              latency();
              return List.of("one", "two");
            });
    when(harness.readTask(eq(endpoint), any()))
        .thenAnswer(
            _ -> {
              latency();
              return Optional.of("---\ncron: 0 0 31 2 *\ntimezone: UTC\n---\nDo the work.");
            });
    var tasks = new TaskService(workspaces, runtime, harness);
    var sequential = pass(workspaces, readyWorkspaces, runtime, tasks, sessions, 1);
    var parallel = pass(workspaces, readyWorkspaces, runtime, tasks, sessions, 8);

    System.out.printf(
        "TASK_RUNNER_LOAD fleet=1000 latency_ms=100 calls_per_pass=3000 sequential_s=%.3f parallel_s=%.3f%n",
        sequential, parallel);
    assertThat(parallel).isLessThan(50);
    assertThat(parallel).isLessThan(sequential / 6);
    verify(harness, times(2000)).taskFiles(endpoint);
    verify(harness, times(4000)).readTask(eq(endpoint), any());
    verifyNoInteractions(sessions);
  }

  private static double pass(
      WorkspaceRepository workspaces,
      ReadyWorkspaces readyWorkspaces,
      WorkspaceRuntime runtime,
      TaskService tasks,
      SessionService sessions,
      int parallelism) {
    var registry = new SimpleMeterRegistry();
    try (var executor = new WorkspaceJobExecutor(parallelism, 10)) {
      new TaskRunner(
              workspaces,
              readyWorkspaces,
              runtime,
              tasks,
              sessions,
              new JobMetrics(registry),
              executor,
              polledWorkspaces())
          .run();
      assertThat(registry.get("control.plane.job.visited").summary().totalAmount()).isEqualTo(1000);
      var duration = registry.get("control.plane.job.duration").timer();
      assertThat(duration.count()).isEqualTo(1);
      return duration.totalTime(TimeUnit.SECONDS);
    } finally {
      registry.close();
    }
  }

  private static VmWorkspaces polledWorkspaces() {
    var result = mock(VmWorkspaces.class);
    when(result.polledTasks(anyList())).thenAnswer(call -> call.getArgument(0));
    return result;
  }

  private static void latency() throws InterruptedException {
    Thread.sleep(100);
  }
}
