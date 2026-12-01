package io.github.kalpak44.workspacedai.api.events;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.*;

import com.sun.net.httpserver.HttpServer;
import io.github.kalpak44.workspacedai.api.ClusterLocks;
import io.github.kalpak44.workspacedai.api.JobMetrics;
import io.github.kalpak44.workspacedai.api.JpaFixtures;
import io.github.kalpak44.workspacedai.api.TestDatabase;
import io.github.kalpak44.workspacedai.api.TestRuntime;
import io.github.kalpak44.workspacedai.api.TestUsers;
import io.github.kalpak44.workspacedai.api.WorkspaceJobExecutor;
import io.github.kalpak44.workspacedai.api.auth.AiUsage;
import io.github.kalpak44.workspacedai.api.auth.ProviderBindings;
import io.github.kalpak44.workspacedai.api.compute.ProvisionedVm;
import io.github.kalpak44.workspacedai.api.compute.VmFirewall;
import io.github.kalpak44.workspacedai.api.compute.VmManager;
import io.github.kalpak44.workspacedai.api.firewall.FirewallRequests;
import io.github.kalpak44.workspacedai.api.firewall.FirewallService;
import io.github.kalpak44.workspacedai.api.harness.Harness;
import io.github.kalpak44.workspacedai.api.harness.HarnessEndpoint;
import io.github.kalpak44.workspacedai.api.harness.OpenCodeHarness;
import io.github.kalpak44.workspacedai.api.provider.ApiKeyCheck;
import io.github.kalpak44.workspacedai.api.provider.ModelProvider;
import io.github.kalpak44.workspacedai.api.runtime.AgentHubClient;
import io.github.kalpak44.workspacedai.api.runtime.AgentHubProperties;
import io.github.kalpak44.workspacedai.api.runtime.WorkspaceRuntime;
import io.github.kalpak44.workspacedai.api.session.Session;
import io.github.kalpak44.workspacedai.api.session.SessionService;
import io.github.kalpak44.workspacedai.api.session.WorkspaceSessionEntity;
import io.github.kalpak44.workspacedai.api.session.WorkspaceSessionRepository;
import io.github.kalpak44.workspacedai.api.task.TaskRunner;
import io.github.kalpak44.workspacedai.api.task.TaskService;
import io.github.kalpak44.workspacedai.api.workspace.ReadyWorkspaces;
import io.github.kalpak44.workspacedai.api.workspace.WorkspaceEvents;
import io.github.kalpak44.workspacedai.api.workspace.WorkspaceRepository;
import io.github.kalpak44.workspacedai.api.workspace.WorkspaceService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import net.javacrumbs.shedlock.core.LockProvider;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.jdbc.autoconfigure.JdbcConnectionDetails;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.ScheduledAnnotationBeanPostProcessor;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT)
@Import({TestDatabase.class, TestRuntime.class})
@Timeout(50)
class VmEventsTest {
  private static final EventFeatures ENABLED = new EventFeatures(true, false);
  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final String REQUEST_ID = "01KBDYKGM00000000000000001";
  @LocalServerPort int port;
  @Autowired VmEventStore store;
  @Autowired WorkspaceSessionRepository sessions;
  @Autowired ClusterLocks clusterLocks;
  @Autowired VmEventRepository events;
  @Autowired VmConnections connections;
  @Autowired VmConnectionRepository connectionRepository;
  @Autowired JdbcConnectionDetails database;
  @Autowired LockProvider locks;
  @Autowired Clock clock;
  @Autowired JpaFixtures fixtures;
  @Autowired WorkspaceService workspaces;
  @Autowired WorkspaceRepository workspaceRepository;
  @Autowired WorkspaceEvents workspaceEvents;
  @Autowired FirewallRequests firewall;
  @Autowired TransactionTemplate transactions;
  @Autowired VmEventChannel disabledChannel;
  @MockitoBean VmManager vmManager;
  @MockitoBean ApiKeyCheck keyCheck;
  @TempDir Path temp;
  private SimpleMeterRegistry metrics;

  @BeforeEach
  void clean() {
    fixtures.update("DELETE FROM vm_event");
    fixtures.update("DELETE FROM vm_connection");
    workspaceRepository.deleteAll();
    metrics = new SimpleMeterRegistry();
    when(keyCheck.accepts(any(), any())).thenReturn(true);
  }

  @Test
  void claimsEachRowOnceAcrossTwoConsumersWithoutHoldingATransactionDuringHandling()
      throws Exception {
    var handler = mock(VmEventHandler.class);
    var started = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    when(handler.prepare(any()))
        .thenAnswer(
            call -> {
              assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
              started.countDown();
              assertThat(release.await(5, TimeUnit.SECONDS)).isTrue();
              return new VmEventHandler.Prepared(null, null, null, null, null);
            });
    var ids = new ArrayList<String>();
    for (int i = 0; i < 3; i++) ids.add(insert("event.services.status", UUID.randomUUID(), "{}"));
    var first = consumer(handler);
    var second = consumer(handler);
    try (var workers = Executors.newFixedThreadPool(2)) {
      var pass = workers.submit(first::poll);
      try {
        assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
        workers.submit(second::poll).get(5, TimeUnit.SECONDS);
        assertThat(processed(ids.getFirst())).isFalse();
      } finally {
        release.countDown();
      }
      pass.get(5, TimeUnit.SECONDS);
      second.poll();
    }
    verify(handler, times(3)).prepare(any());
    verify(handler, times(3)).deliver(any(), any());
    ids.forEach(id -> assertThat(processed(id)).isTrue());
    assertThat(metrics.get("control.plane.events.processed").tag("outcome", "ok").counter().count())
        .isEqualTo(3);
    assertThat(metrics.get("control.plane.events.lag").timer().count()).isEqualTo(3);
  }

  @Test
  void skipLockedDoesNotWaitForARowAnotherTransactionOwns() throws Exception {
    var id = insert("event.services.status", UUID.randomUUID(), "{}");
    var held = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    try (var worker = Executors.newSingleThreadExecutor()) {
      var transaction =
          worker.submit(
              () ->
                  transactions.executeWithoutResult(
                      _ -> {
                        assertThat(events.claimNext("")).isPresent();
                        held.countDown();
                        try {
                          assertThat(release.await(5, TimeUnit.SECONDS)).isTrue();
                        } catch (InterruptedException e) {
                          Thread.currentThread().interrupt();
                          throw new IllegalStateException(e);
                        }
                      }));
      try {
        assertThat(held.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(store.claim("")).isEmpty();
      } finally {
        release.countDown();
      }
      transaction.get(5, TimeUnit.SECONDS);
    }
    assertThat(store.claim("").orElseThrow().getId()).isEqualTo(id);
  }

  @Test
  void failedHandlerRetriesAndExhaustedRowsStayUnprocessed() {
    var handler = mock(VmEventHandler.class);
    when(handler.prepare(any()))
        .thenThrow(new IllegalStateException("unavailable"))
        .thenReturn(new VmEventHandler.Prepared(null, null, null, null, null));
    var id = insert("event.services.status", UUID.randomUUID(), "{}");
    var consumer = consumer(handler);
    consumer.poll();
    assertThat(processed(id)).isFalse();
    consumer.poll();
    assertThat(processed(id)).isTrue();
    assertThat(
            metrics.get("control.plane.events.processed").tag("outcome", "retry").counter().count())
        .isEqualTo(1);

    reset(handler);
    when(handler.prepare(any())).thenThrow(new IllegalStateException("still unavailable"));
    var exhausted = insert("event.services.status", UUID.randomUUID(), "{}");
    for (int i = 0; i < 8; i++) consumer.poll();
    verify(handler, times(5)).prepare(any());
    assertThat(processed(exhausted)).isFalse();
    assertThat(
            metrics
                .get("control.plane.events.processed")
                .tag("outcome", "failed")
                .counter()
                .count())
        .isEqualTo(1);
  }

  @Test
  void harnessHandlersAreFlaggedRetryableScopedToTheWorkspaceAndCounted() {
    var workspace = create();
    var vm = UUID.randomUUID();
    when(vmManager.vms()).thenReturn(List.of(new ProvisionedVm(vm, workspace, "cx23", "READY")));
    var session =
        sessions.saveAndFlush(
            new WorkspaceSessionEntity(
                UUID.randomUUID(), workspace, TestUsers.ADMIN, "/home/workspace", "ses_tracked"));
    sessions.saveAndFlush(
        new WorkspaceSessionEntity(
            UUID.randomUUID(), create(), TestUsers.ADMIN, "/home/workspace", "ses_foreign"));
    var usage = mock(AiUsage.class);
    var bindings = mock(ProviderBindings.class);
    doThrow(new IllegalStateException("receipt unavailable"))
        .doAnswer(
            _ -> {
              assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
              return null;
            })
        .when(bindings)
        .reconcile(workspace);
    doThrow(new IllegalStateException("harness unavailable"))
        .doNothing()
        .when(usage)
        .collect(any());
    var handler =
        new VmEventHandler(
            lookup(),
            firewall,
            mock(AgentHubClient.class),
            mock(TaskDueEvents.class),
            new HarnessEvents(usage, bindings, sessions, clusterLocks));
    var completion =
        insert(
            "event.harness.completion",
            vm,
            "{\"sessionId\":\"ses_tracked\",\"messageId\":\"msg_complete\"}");
    consumer(handler).poll();
    assertThat(processed(completion)).isFalse();
    verifyNoInteractions(usage, bindings);
    var enabled =
        new VmEventConsumer(store, handler, locks, new EventFeatures(true, true), metrics, clock);
    enabled.poll();
    assertThat(processed(completion)).isFalse();
    enabled.poll();
    assertThat(processed(completion)).isTrue();
    var duplicate =
        insert(
            "event.harness.completion",
            vm,
            "{\"sessionId\":\"ses_tracked\",\"messageId\":\"msg_complete\"}");
    var foreign =
        insert(
            "event.harness.completion",
            vm,
            "{\"sessionId\":\"ses_foreign\",\"messageId\":\"msg_foreign\"}");
    var profile =
        insert(
            "event.harness.profile",
            vm,
            "{\"revision\":9007199254740991,\"provider\":\"openai\",\"live\":true}");
    enabled.poll();
    enabled.poll();
    assertThat(processed(duplicate)).isTrue();
    assertThat(processed(foreign)).isTrue();
    assertThat(processed(profile)).isTrue();
    verify(usage, times(3)).collect(argThat(s -> s.getId().equals(session.getId())));
    verify(bindings, times(2)).reconcile(workspace);
    assertThat(
            metrics
                .get("control.plane.events.processed")
                .tags("type", "event.harness.completion", "outcome", "retry")
                .counter()
                .count())
        .isEqualTo(1);
    assertThat(
            metrics
                .get("control.plane.events.processed")
                .tags("type", "event.harness.profile", "outcome", "ok")
                .counter()
                .count())
        .isEqualTo(1);
  }

  @Test
  void onlyNegotiatedHarnessConnectionsSelectTheSafetySweep() {
    var workspace = create();
    var vm = UUID.randomUUID();
    when(vmManager.vms()).thenReturn(List.of(new ProvisionedVm(vm, workspace, "cx23", "READY")));
    fixtures.update(
        "INSERT INTO vm_connection (vm_id,pod,connected_at,capabilities) VALUES (?, 'test', now(), ARRAY['events.v1','harness-events.v1'])",
        vm);
    var enabled = new VmWorkspaces(vmManager, connections, new EventFeatures(true, true), clock);
    assertThat(enabled.harnessEvents()).isEmpty();
    fixtures.update("UPDATE vm_connection SET harness_events_v1=true WHERE vm_id=?", vm);
    assertThat(enabled.harnessEvents()).containsExactly(workspace);
    fixtures.update("DELETE FROM vm_connection WHERE vm_id=?", vm);
    assertThat(enabled.harnessEvents()).isEmpty();
  }

  @Test
  void serviceStatusCompletesWithoutLookingUpAVmAndFutureTypesAreLeftForTheirOwner() {
    var hub = mock(AgentHubClient.class);
    var id = insert("event.services.status", UUID.randomUUID(), "{}");
    var future = insert("event.future", UUID.randomUUID(), "{}");
    consumer(
            new VmEventHandler(
                lookup(), firewall, hub, mock(TaskDueEvents.class), mock(HarnessEvents.class)))
        .poll();
    assertThat(processed(id)).isTrue();
    assertThat(processed(future)).isFalse();
    verifyNoInteractions(vmManager, hub);
  }

  @Test
  void notifyWakesTheConsumerAndTheFeatureFlagPreventsStartup() {
    assertThat(disabledChannel.isRunning()).isFalse();
    assertThat(disabledChannel.isAutoStartup()).isFalse();
    var handler = mock(VmEventHandler.class);
    when(handler.prepare(any()))
        .thenReturn(new VmEventHandler.Prepared(null, null, null, null, null));
    var channel = new VmEventChannel(database, consumer(handler), workspaceEvents, ENABLED);
    try {
      channel.start();
      var id = insert("event.services.status", UUID.randomUUID(), "{}");
      fixtures.queryForObject("SELECT COUNT(*) FROM pg_notify('vm_event', ?)", Long.class, id);
      await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertThat(processed(id)).isTrue());
    } finally {
      channel.stop();
    }
  }

  @Test
  void scheduledThirtySecondPollFindsRowsWithoutNotify() {
    var handler = mock(VmEventHandler.class);
    when(handler.prepare(any()))
        .thenReturn(new VmEventHandler.Prepared(null, null, null, null, null));
    var consumer = consumer(handler);
    var scheduler = new ThreadPoolTaskScheduler();
    scheduler.initialize();
    var scheduling = new ScheduledAnnotationBeanPostProcessor();
    scheduling.setScheduler(scheduler);
    try {
      scheduling.postProcessAfterInitialization(consumer, "testConsumer");
      scheduling.afterSingletonsInstantiated();
      // Let the immediate pass finish, then insert without a notification.
      var first = insert("event.services.status", UUID.randomUUID(), "{}");
      consumer.poll();
      assertThat(processed(first)).isTrue();
      var id = insert("event.services.status", UUID.randomUUID(), "{}");
      await()
          .atMost(Duration.ofSeconds(35))
          .untilAsserted(() -> assertThat(processed(id)).isTrue());
    } finally {
      scheduling.destroy();
      scheduler.shutdown();
    }
  }

  @Test
  void firewallResultUsesTheHubTokenAndRetries404And409WithoutRepeatingTheDecision()
      throws Exception {
    var workspace = create();
    var vm = UUID.randomUUID();
    when(vmManager.vms()).thenReturn(List.of(new ProvisionedVm(vm, workspace, "cx23", "READY")));
    when(vmManager.firewallFor(workspace))
        .thenAnswer(
            _ -> {
              assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
              return new VmFirewall("203.0.113.1", List.of());
            });
    when(vmManager.setFirewall(any(), anyList())).thenAnswer(call -> call.getArgument(1));
    var status = new AtomicInteger(404);
    var requests = new AtomicInteger();
    var token = new AtomicReference<String>();
    var body = new AtomicReference<String>();
    var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/api/v1/internal/vms/" + vm + "/messages",
        exchange -> {
          requests.incrementAndGet();
          token.set(exchange.getRequestHeaders().getFirst("X-Agent-Hub-Token"));
          body.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
          exchange.sendResponseHeaders(status.get(), -1);
          exchange.close();
        });
    server.start();
    try {
      var file = temp.resolve("token");
      Files.writeString(file, "first-token\n");
      var hub =
          new AgentHubClient(
              new AgentHubProperties(
                  URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/api/v1/"),
                  file),
              new OpenCodeHarness(JSON));
      var handler =
          new VmEventHandler(
              lookup(), firewall, hub, mock(TaskDueEvents.class), mock(HarnessEvents.class));
      var consumer = consumer(handler);
      var id =
          insert(
              "event.firewall.request",
              vm,
              "{\"requestId\":\"" + REQUEST_ID + "\",\"text\":\"open 8080\"}");
      consumer.poll();
      assertThat(processed(id)).isFalse();
      assertThat(token.get()).isEqualTo("first-token");
      status.set(409);
      consumer.poll();
      assertThat(processed(id)).isFalse();
      Files.writeString(file, "rotated-token\n");
      status.set(202);
      consumer.poll();
      assertThat(processed(id)).isTrue();
      assertThat(requests).hasValue(3);
      assertThat(token.get()).isEqualTo("rotated-token");
      var sent = JSON.readTree(body.get());
      assertThat(sent.path("type").asString()).isEqualTo("firewall.result");
      assertThat(sent.path("payload").path("requestId").asString()).isEqualTo(REQUEST_ID);
      assertThat(sent.path("payload").path("text").asString()).contains("203.0.113.1");
      verify(vmManager, times(1)).setFirewall(any(), anyList());
    } finally {
      server.stop(0);
    }
  }

  @Test
  void pollingSkipsEventVmsAndDoesNotReadTheirHarness() {
    var workspace = create();
    var vm = UUID.randomUUID();
    when(vmManager.vms()).thenReturn(List.of(new ProvisionedVm(vm, workspace, "cx23", "READY")));
    fixtures.update(
        "INSERT INTO vm_connection (vm_id,pod,connected_at,capabilities) VALUES (?, 'test', now(), ARRAY['events.v1'])",
        vm);
    var lookup = lookup();
    assertThat(lookup.polled(List.of(workspace))).isEmpty();
    var runtime = mock(WorkspaceRuntime.class);
    try (var executor = new WorkspaceJobExecutor(1, 10)) {
      new FirewallRequests(
              workspaceRepository,
              new ReadyWorkspaces(vmManager),
              runtime,
              mock(Harness.class),
              mock(FirewallService.class),
              new JobMetrics(metrics),
              executor,
              lookup)
          .run();
    }
    verifyNoInteractions(runtime);
    fixtures.update("DELETE FROM vm_connection");
    assertThat(lookup.polled(List.of(workspace))).containsExactly(workspace);
  }

  @Test
  void firewallDecisionRechecksOptInForEvents() {
    var workspace = create();
    workspaceRepository.updateFirewallAgentAllowed(workspace, false);
    assertThat(firewall.carryOut(workspace, "open 8080")).startsWith("error:");
    verify(vmManager, never()).setFirewall(any(), anyList());
  }

  @Test
  void filesChangedReachesWorkspaceStreamsOnEveryApiReplica() throws Exception {
    var workspace = create();
    var vm = UUID.randomUUID();
    when(vmManager.vms()).thenReturn(List.of(new ProvisionedVm(vm, workspace, "cx23", "READY")));
    var consumer =
        consumer(
            new VmEventHandler(
                lookup(),
                firewall,
                mock(AgentHubClient.class),
                mock(TaskDueEvents.class),
                mock(HarnessEvents.class)));
    var channel = new VmEventChannel(database, consumer, workspaceEvents, ENABLED);
    // A second replica has its own subscribers; the committed notification must reach both.
    var elsewhere = mock(WorkspaceEvents.class);
    var otherChannel =
        new VmEventChannel(database, consumer(mock(VmEventHandler.class)), elsewhere, ENABLED);
    var request =
        HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1/workspaces/events"))
            .header("Authorization", TestUsers.adminBearer())
            .header("Accept", "text/event-stream")
            .build();
    try (var lines = HttpClient.newHttpClient().send(request, BodyHandlers.ofLines()).body()) {
      var iterator = lines.iterator();
      while (!iterator.next().startsWith("data:")) {
        /* Consume the initial snapshot. */
      }
      channel.start();
      otherChannel.start();
      var id = insert("event.files.changed", vm, "{\"area\":\"tasks\"}");
      consumer.poll();
      assertThat(processed(id)).isTrue();
      var received = new ArrayList<String>();
      String line;
      do {
        line = iterator.next();
        received.add(line);
      } while (!line.startsWith("data:"));
      assertThat(received).contains("event:files.changed", "id:" + id);
      assertThat(line).contains(workspace.toString(), "\"area\":\"tasks\"");
      await()
          .atMost(Duration.ofSeconds(5))
          .untilAsserted(() -> verify(elsewhere).publishFilesChanged(workspace, "tasks", id));
    } finally {
      channel.stop();
      otherChannel.stop();
    }
  }

  @Test
  void taskEventsCreateOneSessionWithTheSharedPromptAndDedupeAcrossConsumers() {
    var workspace = create();
    var vm = UUID.randomUUID();
    when(vmManager.vms()).thenReturn(List.of(new ProvisionedVm(vm, workspace, "cx23", "READY")));
    when(vmManager.vmIdFor(workspace)).thenReturn(Optional.of(vm));
    var runtime = mock(WorkspaceRuntime.class);
    when(runtime.harness(workspace))
        .thenReturn(Optional.of(new HarnessEndpoint(URI.create("http://harness.test"), "")));
    var sessions = mock(SessionService.class);
    var sessionId = UUID.randomUUID();
    when(sessions.createForTask(workspace, "daily"))
        .thenAnswer(
            _ -> {
              assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
              return new Session(sessionId, "daily", "/session", Instant.EPOCH, true, "daily");
            });
    var handler = taskHandler(runtime, sessions);
    var first = insert("event.task.due", vm, taskPayload("2026-12-01T10:00:00Z"));
    var consumer = consumer(handler);
    consumer.poll();
    consumer.poll();
    assertThat(processed(first)).isTrue();
    var duplicate = insert("event.task.due", vm, taskPayload("2026-12-01T10:00:00.000Z"));
    consumer(taskHandler(runtime, sessions)).poll();
    assertThat(processed(duplicate)).isTrue();
    verify(sessions, times(1)).createForTask(workspace, "daily");
    verify(sessions)
        .send(
            workspace,
            sessionId,
            "This is a run of the scheduled task \"daily\" (~/.config/workspaced/tasks/daily.md). Nobody is watching while it runs.\n\nDo the work.");
    verifyNoMoreInteractions(sessions);
    assertThat(
            metrics
                .get("control.plane.events.processed")
                .tags("type", "event.task.due", "outcome", "ok")
                .counter()
                .count())
        .isEqualTo(2);
    var next = insert("event.task.due", vm, taskPayload("2026-12-01T10:01:00Z"));
    consumer.poll();
    assertThat(processed(next)).isTrue();
    verify(sessions, times(2)).createForTask(workspace, "daily");
  }

  @Test
  void stoppedMissingOrReplacedWorkspaceTaskEventsAreProcessedWithoutSessions() {
    var workspace = create();
    var vm = UUID.randomUUID();
    var runtime = mock(WorkspaceRuntime.class);
    var sessions = mock(SessionService.class);
    when(vmManager.vms()).thenReturn(List.of(new ProvisionedVm(vm, workspace, "cx23", "STOPPED")));
    var consumer = consumer(taskHandler(runtime, sessions));
    var stopped = insert("event.task.due", vm, taskPayload("2026-12-01T10:00:00Z"));
    consumer.poll();
    assertThat(processed(stopped)).isTrue();
    when(vmManager.vms())
        .thenReturn(List.of(new ProvisionedVm(vm, UUID.randomUUID(), "cx23", "READY")));
    var missing = insert("event.task.due", vm, taskPayload("2026-12-01T10:01:00Z"));
    consumer.poll();
    assertThat(processed(missing)).isTrue();
    when(vmManager.vms()).thenReturn(List.of(new ProvisionedVm(vm, workspace, "cx23", "READY")));
    when(vmManager.vmIdFor(workspace)).thenReturn(Optional.of(UUID.randomUUID()));
    var replaced = insert("event.task.due", vm, taskPayload("2026-12-01T10:02:00Z"));
    consumer.poll();
    assertThat(processed(replaced)).isTrue();
    verifyNoInteractions(runtime, sessions);
  }

  @Test
  void taskSendRetriesReuseTheSessionAndBillingRefusalsAreProcessed() {
    var workspace = create();
    var vm = UUID.randomUUID();
    when(vmManager.vms()).thenReturn(List.of(new ProvisionedVm(vm, workspace, "cx23", "READY")));
    when(vmManager.vmIdFor(workspace)).thenReturn(Optional.of(vm));
    var runtime = mock(WorkspaceRuntime.class);
    when(runtime.harness(workspace))
        .thenReturn(Optional.of(new HarnessEndpoint(URI.create("http://harness.test"), "")));
    var sessions = mock(SessionService.class);
    var session = new Session(UUID.randomUUID(), "daily", "/session", Instant.EPOCH, true, "daily");
    when(sessions.createForTask(workspace, "daily")).thenReturn(session);
    doThrow(new IllegalStateException("unavailable"))
        .doNothing()
        .when(sessions)
        .send(eq(workspace), eq(session.id()), anyString());
    var consumer = consumer(taskHandler(runtime, sessions));
    var id = insert("event.task.due", vm, taskPayload("2026-12-01T10:00:00Z"));
    consumer.poll();
    assertThat(processed(id)).isFalse();
    var duplicate = insert("event.task.due", vm, taskPayload("2026-12-01T10:00:00Z"));
    var another = consumer(taskHandler(runtime, sessions));
    // The different id cannot create a session while the original delivery is pending.
    var duplicateEvent = events.findById(duplicate).orElseThrow();
    assertThatThrownBy(() -> taskHandler(runtime, sessions).prepare(duplicateEvent))
        .isInstanceOf(IllegalStateException.class);
    verify(sessions, times(1)).createForTask(workspace, "daily");
    consumer.poll();
    another.poll();
    assertThat(processed(id)).isTrue();
    assertThat(processed(duplicate)).isTrue();
    verify(sessions, times(1)).createForTask(workspace, "daily");
    verify(sessions, times(2)).send(eq(workspace), eq(session.id()), anyString());
    doThrow(new IllegalStateException("unavailable"))
        .when(sessions)
        .send(eq(workspace), eq(session.id()), anyString());
    var stoppedRetry = insert("event.task.due", vm, taskPayload("2026-12-01T10:01:00Z"));
    consumer.poll();
    assertThat(processed(stoppedRetry)).isFalse();
    when(vmManager.vms()).thenReturn(List.of(new ProvisionedVm(vm, workspace, "cx23", "STOPPED")));
    consumer.poll();
    assertThat(processed(stoppedRetry)).isTrue();
    verify(sessions, times(2)).createForTask(workspace, "daily");
    verify(sessions, times(3)).send(eq(workspace), eq(session.id()), anyString());
    when(vmManager.vms()).thenReturn(List.of(new ProvisionedVm(vm, workspace, "cx23", "READY")));
    when(sessions.createForTask(workspace, "daily"))
        .thenThrow(new ResponseStatusException(HttpStatus.PAYMENT_REQUIRED));
    var refused = insert("event.task.due", vm, taskPayload("2026-12-01T10:02:00Z"));
    consumer.poll();
    assertThat(processed(refused)).isTrue();
    verify(sessions, times(3)).send(eq(workspace), eq(session.id()), anyString());
  }

  @Test
  void taskRunnerSkipsOnlyTaskCapableVmsAndResumesPollingAfterDisconnect() {
    var pushed = create();
    var polled = create();
    var pushedVm = UUID.randomUUID();
    var polledVm = UUID.randomUUID();
    when(vmManager.vms())
        .thenReturn(
            List.of(
                new ProvisionedVm(pushedVm, pushed, "cx23", "READY"),
                new ProvisionedVm(polledVm, polled, "cx23", "READY")));
    fixtures.update(
        "INSERT INTO vm_connection (vm_id,pod,connected_at,capabilities) VALUES (?, 'test', now(), ARRAY['events.v1','tasks.v1'])",
        pushedVm);
    fixtures.update(
        "INSERT INTO vm_connection (vm_id,pod,connected_at,capabilities) VALUES (?, 'test', now(), ARRAY['events.v1'])",
        polledVm);
    var runtime = mock(WorkspaceRuntime.class);
    var endpoint = new HarnessEndpoint(URI.create("http://harness.test"), "");
    when(runtime.harness(any())).thenReturn(Optional.of(endpoint));
    var harness = mock(Harness.class);
    var tasks = new TaskService(workspaceRepository, runtime, harness);
    try (var executor = new WorkspaceJobExecutor(1, 10)) {
      var runner =
          new TaskRunner(
              workspaceRepository,
              new ReadyWorkspaces(vmManager),
              runtime,
              tasks,
              mock(SessionService.class),
              new JobMetrics(metrics),
              executor,
              lookup());
      runner.run();
      verify(runtime, never()).harness(pushed);
      verify(runtime).harness(polled);
      verify(harness, times(1)).taskFiles(endpoint);
      fixtures.update("DELETE FROM vm_connection WHERE vm_id = ?", pushedVm);
      runner.run();
      verify(runtime).harness(pushed);
      verify(runtime, times(2)).harness(polled);
    }
  }

  private VmEventHandler taskHandler(WorkspaceRuntime runtime, SessionService sessions) {
    return new VmEventHandler(
        lookup(),
        firewall,
        mock(AgentHubClient.class),
        new TaskDueEvents(store, vmManager, workspaceRepository, runtime, sessions),
        mock(HarnessEvents.class));
  }

  private String taskPayload(String minute) {
    return JSON.writeValueAsString(
        Map.of(
            "task",
            "daily",
            "minute",
            minute,
            "prompt",
            "---\ncron: * * * * *\ntimezone: UTC\n---\nDo the work.",
            "sha256",
            "aeca8bf8aa7244b4fb77327fbab59c6087f9e5f73b656bb1eed7f77ceb9d0a8f"));
  }

  private UUID create() {
    return workspaces
        .create(TestUsers.ADMIN, "Events", ModelProvider.OPENROUTER, "sk-test", null, "UTC")
        .id();
  }

  private VmWorkspaces lookup() {
    return new VmWorkspaces(vmManager, connections, ENABLED, clock);
  }

  private VmEventConsumer consumer(VmEventHandler handler) {
    return new VmEventConsumer(store, handler, locks, ENABLED, metrics, clock);
  }

  private String insert(String type, UUID vm, String payload) {
    var id = UUID.randomUUID().toString();
    fixtures.update(
        "INSERT INTO vm_event (id,vm_id,type,payload,received_at) VALUES (?, ?, ?, CAST(? AS jsonb), now())",
        id,
        vm,
        type,
        payload);
    return id;
  }

  private boolean processed(String id) {
    return events.findById(id).orElseThrow().getProcessedAt() != null;
  }
}
