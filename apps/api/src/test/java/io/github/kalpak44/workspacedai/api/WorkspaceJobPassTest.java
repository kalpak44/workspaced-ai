package io.github.kalpak44.workspacedai.api;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import io.github.kalpak44.workspacedai.api.compute.ProvisionedVm;
import io.github.kalpak44.workspacedai.api.compute.VmManager;
import io.github.kalpak44.workspacedai.api.events.VmWorkspaces;
import io.github.kalpak44.workspacedai.api.firewall.FirewallRequests;
import io.github.kalpak44.workspacedai.api.firewall.FirewallService;
import io.github.kalpak44.workspacedai.api.harness.Harness;
import io.github.kalpak44.workspacedai.api.runtime.WorkspaceRuntime;
import io.github.kalpak44.workspacedai.api.session.SessionService;
import io.github.kalpak44.workspacedai.api.task.TaskRunner;
import io.github.kalpak44.workspacedai.api.task.TaskService;
import io.github.kalpak44.workspacedai.api.workspace.ReadyWorkspaces;
import io.github.kalpak44.workspacedai.api.workspace.WorkspaceRepository;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@Timeout(10)
class WorkspaceJobPassTest {

  final VmManager vmManager = mock(VmManager.class);
  final ReadyWorkspaces readyWorkspaces = new ReadyWorkspaces(vmManager);
  final WorkspaceRepository workspaces = mock(WorkspaceRepository.class);
  final WorkspaceRuntime runtime = mock(WorkspaceRuntime.class);
  final SimpleMeterRegistry registry = new SimpleMeterRegistry();
  final JobMetrics metrics = new JobMetrics(registry);

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void visitsEveryWorkspaceOnceDespiteFailureAndWaitsForAllWorkers(boolean firewall)
      throws Exception {
    var ids = ids(31);
    select(ids);
    var started = new CountDownLatch(3);
    var release = new CountDownLatch(1);
    var visits = new ConcurrentHashMap<UUID, AtomicInteger>();
    var active = new AtomicInteger();
    var peak = new AtomicInteger();
    when(runtime.harness(any()))
        .thenAnswer(
            call -> {
              UUID id = call.getArgument(0);
              visits.computeIfAbsent(id, _ -> new AtomicInteger()).incrementAndGet();
              peak.accumulateAndGet(active.incrementAndGet(), Math::max);
              started.countDown();
              try {
                await(release);
                if (id.equals(ids.getFirst())) throw new IllegalStateException("unavailable");
                return Optional.empty();
              } finally {
                active.decrementAndGet();
              }
            });

    try (var executor = new WorkspaceJobExecutor(3, 10);
        var caller = Executors.newVirtualThreadPerTaskExecutor()) {
      var pass = caller.submit(job(firewall, executor));
      try {
        await(started);
        assertThat(pass.isDone()).isFalse();
        assertThat(visits).hasSize(3);
        assertThat(registry.get("control.plane.job.duration").timer().count()).isZero();
      } finally {
        release.countDown();
      }
      pass.get(5, TimeUnit.SECONDS);
    }
    assertThat(visits.keySet()).containsExactlyInAnyOrderElementsOf(ids);
    assertThat(visits.values()).allSatisfy(count -> assertThat(count.get()).isEqualTo(1));
    assertThat(active.get()).isZero();
    assertThat(peak.get()).isEqualTo(3);
    assertThat(registry.get("control.plane.job.visited").summary().totalAmount())
        .isEqualTo(ids.size());
    assertThat(registry.get("control.plane.job.duration").timer().count()).isEqualTo(1);
  }

  @Test
  void taskAndFirewallPassesShareOneBound() throws Exception {
    select(ids(20));
    var started = new CountDownLatch(2);
    var release = new CountDownLatch(1);
    var active = new AtomicInteger();
    var peak = new AtomicInteger();
    when(runtime.harness(any()))
        .thenAnswer(
            _ -> {
              peak.accumulateAndGet(active.incrementAndGet(), Math::max);
              started.countDown();
              try {
                await(release);
                return Optional.empty();
              } finally {
                active.decrementAndGet();
              }
            });
    try (var executor = new WorkspaceJobExecutor(2, 10);
        var callers = Executors.newVirtualThreadPerTaskExecutor()) {
      var tasks = callers.submit(job(false, executor));
      var firewall = callers.submit(job(true, executor));
      try {
        await(started);
        assertThat(tasks.isDone()).isFalse();
        assertThat(firewall.isDone()).isFalse();
      } finally {
        release.countDown();
      }
      tasks.get(5, TimeUnit.SECONDS);
      firewall.get(5, TimeUnit.SECONDS);
    }
    assertThat(peak.get()).isEqualTo(2);
    verify(runtime, times(40)).harness(any());
    for (var job : List.of("TaskRunner", "FirewallRequests")) {
      assertThat(registry.get("control.plane.job.visited").tag("job", job).summary().totalAmount())
          .isEqualTo(20);
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void interruptedSchedulerStillWaitsAndKeepsItsInterruptFlag(boolean firewall) throws Exception {
    select(ids(2));
    var started = new CountDownLatch(2);
    var release = new CountDownLatch(1);
    var finished = new CountDownLatch(1);
    var interrupted = new AtomicBoolean();
    when(runtime.harness(any()))
        .thenAnswer(
            _ -> {
              started.countDown();
              await(release);
              return Optional.empty();
            });
    try (var executor = new WorkspaceJobExecutor(2, 10)) {
      var scheduler =
          Thread.ofVirtual()
              .start(
                  () -> {
                    job(firewall, executor).run();
                    interrupted.set(Thread.currentThread().isInterrupted());
                    finished.countDown();
                  });
      try {
        await(started);
        scheduler.interrupt();
        assertThat(finished.await(100, TimeUnit.MILLISECONDS)).isFalse();
        assertThat(registry.get("control.plane.job.duration").timer().count()).isZero();
      } finally {
        release.countDown();
      }
      await(finished);
      assertThat(interrupted.get()).isTrue();
      verify(runtime, times(2)).harness(any());
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void filtersBothJobsAndRetainsFirewallOptIn(boolean firewall) {
    var ids = ids(4);
    select(ids);
    when(workspaces.findFirewallAgentAllowedIds())
        .thenReturn(List.of(ids.get(1), ids.get(2), ids.get(3)));
    when(vmManager.vms())
        .thenReturn(
            List.of(
                new ProvisionedVm(UUID.randomUUID(), ids.get(0), "cx23", "READY"),
                new ProvisionedVm(UUID.randomUUID(), ids.get(1), "cx23", "READY"),
                new ProvisionedVm(UUID.randomUUID(), ids.get(2), "cx23", "STOPPED")));

    try (var executor = new WorkspaceJobExecutor(2, 10)) {
      job(firewall, executor).run();
    }

    verify(runtime).harness(ids.get(1));
    if (!firewall) verify(runtime).harness(ids.get(0));
    verifyNoMoreInteractions(runtime);
    verify(vmManager).vms();
    assertThat(registry.get("control.plane.job.visited").summary().totalAmount())
        .isEqualTo(firewall ? 1 : 2);
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void vmManagerFailureFallsBackToEachJobsOriginalSelection(boolean firewall) {
    var ids = ids(4);
    select(ids);
    var allowed = ids.subList(1, ids.size());
    when(workspaces.findFirewallAgentAllowedIds()).thenReturn(allowed);
    when(vmManager.vms()).thenThrow(new IllegalStateException("unavailable"));

    try (var executor = new WorkspaceJobExecutor(2, 10)) {
      job(firewall, executor).run();
    }

    var expected = firewall ? allowed : ids;
    for (var id : expected) verify(runtime).harness(id);
    verifyNoMoreInteractions(runtime);
    verify(vmManager).vms();
    assertThat(registry.get("control.plane.job.visited").summary().totalAmount())
        .isEqualTo(expected.size());
  }

  @Test
  void workerFailureStillVisitsAndDrainsEveryItemUnderBackpressure() {
    var visited = ConcurrentHashMap.<Integer>newKeySet();
    try (var executor = new WorkspaceJobExecutor(2, 10)) {
      assertThatThrownBy(
              () ->
                  executor.forEach(
                      IntStream.range(0, 100).boxed().toList(),
                      item -> {
                        visited.add(item);
                        if (item == 0) throw new IllegalStateException("unavailable");
                      }))
          .hasCauseInstanceOf(IllegalStateException.class);
    }
    assertThat(visited)
        .containsExactlyInAnyOrderElementsOf(IntStream.range(0, 100).boxed().toList());
  }

  @Test
  void rejectsConcurrencyThatWouldExhaustTheDatabasePool() {
    for (var parallelism : new int[] {0, -1, 10, 11}) {
      assertThatIllegalArgumentException()
          .isThrownBy(() -> new WorkspaceJobExecutor(parallelism, 10));
    }
  }

  @Test
  void closingTheExecutorDrainsWorkAndRejectsNewPasses() throws Exception {
    var executor = new WorkspaceJobExecutor(1, 10);
    var started = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    try (var callers = Executors.newVirtualThreadPerTaskExecutor()) {
      var pass =
          callers.submit(
              () ->
                  executor.forEach(
                      List.of(1),
                      _ -> {
                        started.countDown();
                        await(release);
                      }));
      await(started);
      var closing = callers.submit(executor::close);
      try {
        assertThatThrownBy(() -> closing.get(100, TimeUnit.MILLISECONDS))
            .isInstanceOf(TimeoutException.class);
      } finally {
        release.countDown();
      }
      pass.get(5, TimeUnit.SECONDS);
      closing.get(5, TimeUnit.SECONDS);
    } finally {
      executor.close();
    }
    assertThatThrownBy(() -> executor.forEach(List.of(1), _ -> {}))
        .isInstanceOf(RejectedExecutionException.class);
  }

  private VmWorkspaces polledWorkspaces() {
    var result = mock(VmWorkspaces.class);
    when(result.polled(anyList())).thenAnswer(call -> call.getArgument(0));
    when(result.polledTasks(anyList())).thenAnswer(call -> call.getArgument(0));
    return result;
  }

  private Runnable job(boolean firewall, WorkspaceJobExecutor executor) {
    if (firewall) {
      return new FirewallRequests(
              workspaces,
              readyWorkspaces,
              runtime,
              mock(Harness.class),
              mock(FirewallService.class),
              metrics,
              executor,
              polledWorkspaces())
          ::run;
    }
    return new TaskRunner(
            workspaces,
            readyWorkspaces,
            runtime,
            mock(TaskService.class),
            mock(SessionService.class),
            metrics,
            executor,
            polledWorkspaces())
        ::run;
  }

  private void select(List<UUID> ids) {
    when(vmManager.vms())
        .thenReturn(
            ids.stream()
                .map(id -> new ProvisionedVm(UUID.randomUUID(), id, "cx23", "READY"))
                .toList());
    when(workspaces.findAllIds()).thenReturn(ids);
    when(workspaces.findFirewallAgentAllowedIds()).thenReturn(ids);
  }

  private static List<UUID> ids(int count) {
    return IntStream.range(0, count).mapToObj(_ -> UUID.randomUUID()).toList();
  }

  private static void await(CountDownLatch latch) {
    try {
      assertThat(latch.await(5, TimeUnit.SECONDS)).isTrue();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new AssertionError(e);
    }
  }
}
