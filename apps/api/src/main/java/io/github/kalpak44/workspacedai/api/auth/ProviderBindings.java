package io.github.kalpak44.workspacedai.api.auth;

import io.github.kalpak44.workspacedai.api.ClusterLocks;
import io.github.kalpak44.workspacedai.api.JobMetrics;
import io.github.kalpak44.workspacedai.api.events.VmWorkspaces;
import io.github.kalpak44.workspacedai.api.harness.Harness;
import io.github.kalpak44.workspacedai.api.provider.*;
import io.github.kalpak44.workspacedai.api.runtime.WorkspaceRuntime;
import io.github.kalpak44.workspacedai.api.workspace.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

/** Durable intent before I/O; readiness receipts, never enqueue/status, advance active state. */
@Service
public class ProviderBindings {
  private final Harness harness;
  private final WorkspaceRepository workspaces;
  private final AiConnectorRepository connectors;
  private final WorkspaceRuntime runtime;
  private final ApiKeyCheck checks;
  private final SecretBox box;
  private final TransactionTemplate tx;
  private final boolean openaiEnabled;
  private final Clock clock;
  private final Duration timeout;
  private final ClusterLocks locks;
  static final Duration ROUTING_LEASE = Duration.ofMinutes(10);
  static final String ROUTING_LOCK_PREFIX = "provider-routing-";
  static final String PHASE_NONE = "NONE";
  static final String PHASE_STAGED = "STAGED";
  static final String PHASE_APPLYING = "APPLYING";
  static final String PHASE_ROLLING_BACK = "ROLLING_BACK";
  static final String PHASE_BLOCKED = "BLOCKED";
  static final String SUPERSEDED_RUNTIME = "SUPERSEDED_RUNTIME";
  // A connector chosen while blocked. The runtime's profile is still unverified, so sending stays
  // blocked until the restart that applies this choice is confirmed.
  static final String RETARGETED = "RETARGETED";
  static final String CHATGPT_PROFILE = "openai-chatgpt";

  private final JobMetrics metrics;
  private final VmWorkspaces eventWorkspaces;

  public ProviderBindings(
      WorkspaceRepository workspaces,
      Harness harness,
      AiConnectorRepository connectors,
      WorkspaceRuntime runtime,
      ApiKeyCheck checks,
      AuthProperties auth,
      TransactionTemplate tx,
      ClusterLocks locks,
      @Value("${workspaced.ai.openai-api-key-enabled:true}") boolean enabled,
      @Value("${workspaced.ai.provider-restart-timeout:PT3M}") Duration timeout,
      JobMetrics metrics,
      VmWorkspaces eventWorkspaces) {
    this.metrics = metrics;
    this.eventWorkspaces = eventWorkspaces;
    this.harness = harness;
    this.workspaces = workspaces;
    this.connectors = connectors;
    this.runtime = runtime;
    this.checks = checks;
    this.box = new SecretBox(auth.jwtSecret(), "workspaced-ai-connectors");
    this.tx = tx;
    this.locks = locks;
    this.openaiEnabled = enabled;
    this.clock = Clock.systemUTC();
    this.timeout = timeout;
  }

  public void requireEnabled(String provider) {
    if (provider.equals(ModelProvider.OPENAI.id()) && !openaiEnabled)
      throw conflict("Experimental OpenAI API-key binding is disabled");
  }

  static ResponseStatusException conflict(String message) {
    return new ResponseStatusException(HttpStatus.CONFLICT, message);
  }

  private WorkspaceEntity owned(UUID id) {
    return workspaces
        .findById(id)
        .filter(w -> w.getOwnerId().equals(CurrentUser.id()))
        .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "no workspace"));
  }

  private AiConnectorEntity connector(WorkspaceEntity w, UUID id) {
    return connectors
        .findById(id)
        .filter(c -> c.getOwnerId().equals(w.getOwnerId()))
        .orElseThrow(() -> conflict("Connector is no longer authorized"));
  }

  private String key(AiConnectorEntity c) {
    return box.open(c.encryptedKey()).orElseThrow(() -> conflict("Reconnect the AI connector"));
  }

  private void usable(AiConnectorEntity c) {
    if (c.isChatGpt()) {
      key(c);
      return;
    }
    requireEnabled(c.getProvider());
    var provider = ModelProvider.byId(c.getProvider()).orElseThrow();
    if (!checks.accepts(provider, key(c))) throw new ApiKeyRejectedException(provider);
  }

  public void stage(WorkspaceEntity w, AiConnectorEntity c) {
    if (c.getWorkspaceId() != null && !c.getWorkspaceId().equals(w.getId()))
      throw conflict("Sign in to ChatGPT separately in this workspace");
    var locked = workspaces.findLockedById(w.getId()).orElseThrow();
    var state = locked.getProviderChange();
    if (locked.isDraft()) throw conflict("Launch the workspace before staging a provider change");
    if (state.inFlight())
      throw conflict("Wait for the provider restart before selecting another connector");
    if (state.phase.equals(PHASE_BLOCKED) && SUPERSEDED_RUNTIME.equals(state.error))
      throw conflict("A newer runtime binding requires operator reconciliation");
    usable(c);
    if (locked.isChatGptSetup()) {
      if (!c.isChatGpt()) throw conflict("Connect ChatGPT to finish this workspace setup");
      // This fresh workspace already runs the ChatGPT-only profile, with no prior key or
      // traffic to migrate. Authenticate before unblocking its first request.
      activateConnection(locked, c);
      locked.activateProvider(c.getId(), c.getProvider());
      locked.setChatGptSetup(false);
      return;
    }

    state.pending = c.getId();
    state.targetKey = box.seal(key(c));
    if (state.phase.equals(PHASE_BLOCKED)) {
      state.error = RETARGETED;
    } else {
      state.phase = PHASE_STAGED;
      state.error = null;
    }
    locked.setSecretsPendingRestart(true);
  }

  public ProviderBindingsStatus status(UUID id) {
    owned(id);
    reconcile(id);
    var w = owned(id);
    var s = w.getProviderChange();
    return new ProviderBindingsStatus(
        choice(w, w.getAiConnectorId()),
        choice(w, s.pending),
        connectors.findAllByOwnerIdOrderByNameAscIdAsc(w.getOwnerId()).stream()
            .filter(
                c ->
                    (c.getWorkspaceId() == null || c.getWorkspaceId().equals(id))
                        && (c.isChatGpt()
                            || c.getProvider().equals(ModelProvider.OPENROUTER.id())
                            || c.getProvider().equals(ModelProvider.DEEPSEEK.id())
                            || (openaiEnabled
                                && c.getProvider().equals(ModelProvider.OPENAI.id()))))
            .map(ProviderBindings::choice)
            .toList(),
        s.phase,
        s.error,
        w.isSecretsPendingRestart(),
        w.isChatGptSetup());
  }

  static ProviderBindingsChoice choice(AiConnectorEntity connector) {
    return new ProviderBindingsChoice(
        connector.getId(),
        connector.getName(),
        connector.getProvider(),
        connector.isTrial(),
        connector.getAuthType(),
        connector.getWorkspaceId());
  }

  private ProviderBindingsChoice choice(WorkspaceEntity w, UUID id) {
    return id == null
        ? null
        : connectors
            .findById(id)
            .filter(c -> c.getOwnerId().equals(w.getOwnerId()))
            .map(ProviderBindings::choice)
            .orElse(null);
  }

  /** Called outside WorkspaceService's transaction. The phase commits before any remote write. */
  public boolean restart(UUID id) {
    return locks.call(ROUTING_LOCK_PREFIX + id, ROUTING_LEASE, () -> restartLocked(id));
  }

  private boolean restartLocked(UUID id) {
    if (workspaces.findById(id).orElseThrow().getProviderChange().phase.equals(PHASE_NONE))
      return false;
    var command =
        tx.execute(
            _ -> {
              var w = workspaces.findLockedById(id).orElseThrow();
              var s = w.getProviderChange();
              if (s.phase.equals(PHASE_NONE)) return Optional.<ProviderBindingsDispatch>empty();
              if (s.inFlight()) return Optional.of(dispatch(w));
              if (s.phase.equals(PHASE_BLOCKED)) {
                if (SUPERSEDED_RUNTIME.equals(s.error))
                  throw conflict("A newer runtime binding requires operator reconciliation");
                // A connector chosen while blocked is what the user wants now; otherwise restore
                // the previous one, and when that cannot be, try the pending one again.
                if (!RETARGETED.equals(s.error)) {
                  var back = rollback(w);
                  if (back != null) return Optional.of(back);
                }
                if (s.pending == null) return Optional.<ProviderBindingsDispatch>empty();
              }
              return Optional.of(apply(w));
            });
    send(
        command.orElseThrow(
            () -> conflict("The previous binding cannot be restored; sending remains blocked")));
    return true;
  }

  /**
   * Starts the restart onto the pending connector; refuses one no longer usable, which leaves the
   * transaction, and so the phase, as it was.
   */
  private ProviderBindingsDispatch apply(WorkspaceEntity w) {
    var s = w.getProviderChange();
    var target = connector(w, s.pending);
    usable(target);
    if (!key(target).equals(box.open(s.targetKey).orElseThrow()))
      throw conflict("Connector changed; select it again");
    s.previousKey =
        w.getAiConnectorId() == null ? null : box.seal(key(connector(w, w.getAiConnectorId())));
    s.configurationRevision = w.getConfigurationRevision();
    s.phase = PHASE_APPLYING;
    s.revision++;
    s.deadline = clock.instant().plus(timeout);
    s.error = null;
    return dispatch(w);
  }

  private ProviderBindingsDispatch dispatch(WorkspaceEntity w) {
    var s = w.getProviderChange();
    return new ProviderBindingsDispatch(
        w.getId(),
        s.revision,
        runtimeProvider(
            connector(w, s.phase.equals(PHASE_ROLLING_BACK) ? w.getAiConnectorId() : s.pending)),
        s.phase.equals(PHASE_ROLLING_BACK) ? s.previousKey : s.targetKey);
  }

  static String runtimeProvider(AiConnectorEntity c) {
    return c.isChatGpt() ? CHATGPT_PROFILE : c.getProvider();
  }

  private void activateConnection(WorkspaceEntity w, AiConnectorEntity c) {
    if (c.getProvider().equals(ModelProvider.OPENAI.id())) {
      var endpoint =
          runtime.harness(w.getId()).orElseThrow(() -> conflict("Workspace is not ready"));
      // A previous ChatGPT login must not override an API-key profile.
      harness.activateOpenAiConnection(
          endpoint, "workspaced-" + c.getId(), c.getName(), key(c), c.isChatGpt());
    }
    var oldId =
        w.getProviderChange().phase.equals(PHASE_ROLLING_BACK)
            ? w.getProviderChange().pending
            : w.getAiConnectorId();
    if (oldId == null || oldId.equals(c.getId())) return;
    var old = connector(w, oldId);
    if (old.getProvider().equals(ModelProvider.OPENAI.id()) && !old.isChatGpt()) {
      // API keys are recoverable from the encrypted connector. Do not retain extra copies in
      // workspace databases after switching away; OAuth entries must retain rotated tokens.
      harness.removeOpenAiConnection(
          runtime.harness(w.getId()).orElseThrow(() -> conflict("Workspace is not ready")),
          "workspaced-" + oldId);
    }
  }

  private void send(ProviderBindingsDispatch command) {
    try {
      runtime.restartProvider(
          command.workspace(),
          command.revision(),
          command.provider(),
          command.provider().equals(CHATGPT_PROFILE)
              ? "managed-chatgpt"
              : box.open(command.sealedKey()).orElseThrow());
    } catch (RuntimeException _) {
      /* Receipt/retry resolves uncertain transport outcomes; no activation here. */
    }
  }

  public void reconcile(UUID id) {
    var row = workspaces.findById(id).orElse(null);
    if (row == null || !row.getProviderChange().inFlight()) return;
    locks.call(
        ROUTING_LOCK_PREFIX + id,
        ROUTING_LEASE,
        () -> {
          reconcileLocked(id);
          return null;
        });
  }

  private void reconcileLocked(UUID id) {
    var before = workspaces.findById(id).orElse(null);
    if (before == null || !before.getProviderChange().inFlight()) return;
    var revision = before.getProviderChange().revision;
    var observed = providerReceipt(id);
    var command = tx.execute(_ -> reconcileObserved(id, revision, observed));
    if (command != null) send(command);
  }

  private WorkspaceRuntime.ProviderReceipt providerReceipt(UUID id) {
    try {
      return runtime.providerReceipt(id);
    } catch (RuntimeException _) {
      // Keep durable intent when the runtime cannot be reached.
      return null;
    }
  }

  private @Nullable ProviderBindingsDispatch reconcileObserved(
      UUID id, long revision, WorkspaceRuntime.ProviderReceipt observed) {
    var w = workspaces.findLockedById(id).orElse(null);
    if (w == null) return null;
    var s = w.getProviderChange();
    if (s.revision != revision || !s.inFlight()) return null;
    if (ready(observed, revision)) {
      if (s.phase.equals(PHASE_APPLYING)) return completeActivation(w);
      completeRollback(w);
      return null;
    }
    if (observed != null && observed.revision() != null && observed.revision() > revision) {
      s.phase = PHASE_BLOCKED;
      s.error = SUPERSEDED_RUNTIME;
      return null;
    }
    if (clock.instant().isBefore(s.deadline)) return dispatch(w);
    if (s.phase.equals(PHASE_ROLLING_BACK) || s.previousKey == null) {
      s.phase = PHASE_BLOCKED;
      s.error = "RESTART_TIMEOUT";
      return null;
    }
    return rollback(w);
  }

  static boolean ready(WorkspaceRuntime.ProviderReceipt observed, long revision) {
    return observed != null
        && Objects.equals(observed.revision(), revision)
        && Objects.equals(observed.readyRevision(), revision);
  }

  private ProviderBindingsDispatch completeActivation(WorkspaceEntity w) {
    var s = w.getProviderChange();
    var target = connector(w, s.pending);
    try {
      usable(target);
      if (!key(target).equals(box.open(s.targetKey).orElseThrow()))
        throw conflict("Target changed");
    } catch (RuntimeException _) {
      return rollback(w);
    }
    try {
      activateConnection(w, target);
    } catch (RuntimeException _) {
      // OpenCode's HTTP server can become ready before its integration plugins.
      return clock.instant().isBefore(s.deadline) ? null : rollback(w);
    }
    w.activateProvider(target.getId(), target.getProvider());
    s.pending = null;
    s.targetKey = null;
    s.phase = PHASE_NONE;
    s.previousKey = null;
    s.deadline = null;
    s.error = null;
    if (w.getConfigurationRevision() == s.configurationRevision) w.setSecretsPendingRestart(false);
    return null;
  }

  private void completeRollback(WorkspaceEntity w) {
    var s = w.getProviderChange();
    try {
      activateConnection(w, connector(w, w.getAiConnectorId()));
    } catch (RuntimeException _) {
      if (!clock.instant().isBefore(s.deadline)) {
        s.phase = PHASE_BLOCKED;
        s.error = "PREVIOUS_CONNECTION_UNAVAILABLE";
      }
      return;
    }
    s.phase = PHASE_STAGED;
    s.previousKey = null;
    s.deadline = null;
    s.error = "RESTART_FAILED_ROLLED_BACK";
    w.setSecretsPendingRestart(true);
  }

  private ProviderBindingsDispatch rollback(WorkspaceEntity w) {
    var s = w.getProviderChange();
    try {
      if (s.previousKey == null) throw conflict("No authorized previous credential snapshot");
      var active = connector(w, w.getAiConnectorId());
      if (!key(active).equals(box.open(s.previousKey).orElseThrow())
          || (!active.isChatGpt()
              && !checks.accepts(
                  ModelProvider.byId(active.getProvider()).orElseThrow(), key(active))))
        throw conflict("Previous binding unavailable");
      s.phase = PHASE_ROLLING_BACK;
      s.revision++;
      s.deadline = clock.instant().plus(timeout);
      s.error = "RESTART_FAILED";
      return dispatch(w);
    } catch (RuntimeException _) {
      s.phase = PHASE_BLOCKED;
      s.error = "PREVIOUS_BINDING_UNAVAILABLE";
      return null;
    }
  }

  /**
   * Fence request dispatch against provider restarts, without holding a DB connection. Active
   * provider/credits are usable while merely staged, never while a transition is ambiguous.
   */
  public void route(UUID id, Runnable action) {
    locks.call(
        ROUTING_LOCK_PREFIX + id,
        ROUTING_LEASE,
        () -> {
          requireRoutable(id);
          action.run();
          return null;
        });
  }

  public void requireRoutable(UUID id) {
    var w =
        workspaces
            .findById(id)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "no workspace"));
    if (w.isChatGptSetup()) throw conflict("Connect ChatGPT in Profile before sending messages");
    if (w.getProviderChange().blocked()) throw conflict("Provider restart is not ready");
    if (w.getAiConnectorId() != null) connector(w, w.getAiConnectorId());
  }

  public void requireUnreferenced(UUID connectorId) {
    if (workspaces.findAll().stream()
        .anyMatch(
            w ->
                Objects.equals(w.getAiConnectorId(), connectorId)
                    || Objects.equals(w.getProviderChange().pending, connectorId)))
      throw conflict("Select and activate another connector before disconnecting this one");
  }

  @Scheduled(fixedDelayString = "${workspaced.ai.provider-reconcile-ms:10000}")
  public void reconcile() {
    reconcile(false);
  }

  @Scheduled(fixedDelay = 15, initialDelay = 15, timeUnit = TimeUnit.MINUTES)
  public void reconcileSafety() {
    reconcile(true);
  }

  private void reconcile(boolean safety) {
    var eventDriven = eventWorkspaces.harnessEvents();
    if (safety && eventDriven.isEmpty()) return;
    try (var pass = metrics.start("ProviderBindings")) {
      for (var w : workspaces.findAllByDraftFalse()) {
        if (eventDriven.contains(w.getId()) != safety) continue;
        pass.visit();
        if (w.getProviderChange().inFlight())
          try {
            reconcile(w.getId());
          } catch (RuntimeException _) {
            /* One unavailable workspace must not starve others. State stays gated. */
          }
      }
    }
  }
}
