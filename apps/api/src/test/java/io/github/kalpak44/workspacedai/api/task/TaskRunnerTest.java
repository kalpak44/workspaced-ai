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
import io.github.kalpak44.workspacedai.api.session.Session;
import io.github.kalpak44.workspacedai.api.session.SessionService;
import io.github.kalpak44.workspacedai.api.workspace.ReadyWorkspaces;
import io.github.kalpak44.workspacedai.api.workspace.WorkspaceRepository;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.net.URI;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class TaskRunnerTest {

  final VmManager vmManager = mock(VmManager.class);
  final ReadyWorkspaces readyWorkspaces = new ReadyWorkspaces(vmManager);
  final WorkspaceRepository workspaces = mock(WorkspaceRepository.class);
  final WorkspaceRuntime runtime = mock(WorkspaceRuntime.class);
  final Harness harness = mock(Harness.class);
  final SessionService sessions = mock(SessionService.class);
  final WorkspaceJobExecutor executor = new WorkspaceJobExecutor(3, 10);
  final TaskRunner runner =
      new TaskRunner(
          workspaces,
          readyWorkspaces,
          runtime,
          new TaskService(workspaces, runtime, harness),
          sessions,
          new JobMetrics(new SimpleMeterRegistry()),
          executor,
          polledWorkspaces());

  private VmWorkspaces polledWorkspaces() {
    var result = mock(VmWorkspaces.class);
    when(result.polledTasks(anyList())).thenAnswer(call -> call.getArgument(0));
    return result;
  }

  @AfterEach
  void closeExecutor() {
    executor.close();
  }

  @Test
  void usesTheSameMinuteForEveryWorkspaceInTheParallelPass() {
    var ids = IntStream.range(0, 100).mapToObj(_ -> UUID.randomUUID()).toList();
    when(workspaces.findAllIds()).thenReturn(ids);
    when(vmManager.vms())
        .thenReturn(
            ids.stream()
                .map(id -> new ProvisionedVm(UUID.randomUUID(), id, "cx23", "READY"))
                .toList());
    var minutes = new ConcurrentLinkedQueue<Instant>();
    var observed = spy(runner);
    doAnswer(
            call -> {
              minutes.add(call.getArgument(1));
              return null;
            })
        .when(observed)
        .runDue(any(), any());

    observed.run();

    assertThat(minutes).hasSize(ids.size());
    assertThat(minutes.stream().distinct()).hasSize(1);
    var minute = minutes.peek();
    assertThat(minute).isEqualTo(minute.truncatedTo(ChronoUnit.MINUTES));
    for (var id : ids) verify(observed).runDue(id, minute);
  }

  @Test
  void rereadsChangedContentsAndStopsRunningDeletedFilesWithoutListingTimestamps() {
    var workspace = UUID.randomUUID();
    var endpoint = new HarnessEndpoint(URI.create("http://harness.example.test"), "");
    var sessionId = UUID.randomUUID();
    when(runtime.harness(workspace)).thenReturn(Optional.of(endpoint));
    when(harness.taskFiles(endpoint)).thenReturn(List.of("daily"), List.of("daily"), List.of());
    when(harness.readTask(endpoint, "daily"))
        .thenReturn(
            Optional.of("---\ncron: * * * * *\ntimezone: UTC\n---\nFirst prompt."),
            Optional.of("---\ncron: * * * * *\ntimezone: UTC\n---\nChanged prompt."));
    when(sessions.createForTask(workspace, "daily"))
        .thenReturn(new Session(sessionId, "daily", "/session", Instant.EPOCH, true, "daily"));

    var minute = Instant.parse("2026-12-01T10:00:00Z");
    runner.runDue(workspace, minute);
    runner.runDue(workspace, minute.plusSeconds(60));
    runner.runDue(workspace, minute.plusSeconds(120));

    verify(harness, times(3)).taskFiles(endpoint);
    verify(harness, times(2)).readTask(endpoint, "daily");
    verify(sessions, times(2)).createForTask(workspace, "daily");
    var prefix =
        "This is a run of the scheduled task \"daily\" (~/.config/workspaced/tasks/daily.md)."
            + " Nobody is watching while it runs.\n\n";
    verify(sessions).send(workspace, sessionId, prefix + "First prompt.");
    verify(sessions).send(workspace, sessionId, prefix + "Changed prompt.");
    verifyNoMoreInteractions(sessions);
  }
}
