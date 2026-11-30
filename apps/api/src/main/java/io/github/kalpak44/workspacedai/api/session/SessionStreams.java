package io.github.kalpak44.workspacedai.api.session;

import io.github.kalpak44.workspacedai.api.SseOutbox;
import io.github.kalpak44.workspacedai.api.harness.Harness;
import io.github.kalpak44.workspacedai.api.harness.HarnessEvent;
import io.github.kalpak44.workspacedai.api.harness.HarnessEventEnvelope;
import io.github.kalpak44.workspacedai.api.workspace.WorkspaceAccessEnded;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * Relays one OpenCode V2 event connection per workspace to every browser watching its sessions. The
 * connection's reader only queues each event on every browser's own {@link SseOutbox}, so a browser
 * that stops reading cannot hold up the others, and an event that fails to relay is dropped rather
 * than ending the connection for all of them.
 */
@Component
public class SessionStreams {

  static final Logger LOG = LoggerFactory.getLogger(SessionStreams.class);

  private final Harness harness;
  private final WorkspaceSessionRepository sessions;
  private final Map<UUID, SessionStreamsHub> hubs = new HashMap<>();
  private final Map<SseEmitter, SessionStreamsSubscriber> subscribers = new HashMap<>();

  public SessionStreams(Harness harness, WorkspaceSessionRepository sessions) {
    this.harness = harness;
    this.sessions = sessions;
  }

  /**
   * @param userId who is watching, so their streams close when they lose the workspace
   */
  public synchronized SseEmitter subscribe(SessionServiceTarget target, UUID userId) {
    var emitter = new SseEmitter(0L);
    try {
      emitter.send(SseEmitter.event().comment("connected"));
    } catch (IOException e) {
      emitter.completeWithError(e);
      return emitter;
    }
    var subscriber =
        new SessionStreamsSubscriber(
            target, userId, emitter, new SseOutbox(emitter, "session-events-" + target.id()));
    subscribers.put(emitter, subscriber);
    var hub = hubs.computeIfAbsent(target.workspaceId(), ignored -> new SessionStreamsHub());
    hub.add(subscriber);
    try {
      if (hub.upstream == null) {
        hub.upstream =
            harness.stream(
                target.endpoint(),
                envelope -> relay(target.workspaceId(), envelope),
                () -> ended(target.workspaceId(), hub));
      }
      // Start listening before taking the snapshot. The subscribe lock keeps newer relayed
      // status events behind it, so reconnecting browsers recover replies already in progress.
      subscriber
          .outbox()
          .offer(
              sse(
                  new HarnessEvent.Status(
                      harness.busy(target.endpoint(), target.harnessSessionId()))));
    } catch (RuntimeException e) {
      hub.remove(subscriber);
      subscribers.remove(emitter);
      if (hub.empty()) {
        hubs.remove(target.workspaceId());
        close(hub.upstream);
      }
      subscriber.outbox().close();
      emitter.completeWithError(e);
      return emitter;
    }
    emitter.onCompletion(() -> close(emitter));
    emitter.onTimeout(() -> close(emitter));
    emitter.onError(e -> close(emitter));
    return emitter;
  }

  private void relay(UUID workspaceId, HarnessEventEnvelope envelope) {
    ArrayList<SessionStreamsSubscriber> recipients;
    synchronized (this) {
      var hub = hubs.get(workspaceId);
      if (hub == null) {
        return;
      }
      recipients = hub.recipients(envelope.sessionId());
    }
    var event = envelope.event();
    try {
      if (event instanceof HarnessEvent.Title(var title)) {
        // Once per session, however many browsers are watching it.
        recipients.stream()
            .map(subscriber -> subscriber.target().id())
            .distinct()
            .forEach(id -> sessions.retitle(id, title));
      }
      // A builder per browser: building one appends to it, so it cannot be shared.
      recipients.forEach(subscriber -> subscriber.outbox().offer(sse(event)));
    } catch (RuntimeException e) {
      LOG.warn("dropped a {} event for workspace {}", event.name(), workspaceId, e);
    }
  }

  static SseEmitter.SseEventBuilder sse(HarnessEvent event) {
    return event instanceof HarnessEvent.Heartbeat
        ? SseEmitter.event().comment("keepalive")
        : SseEmitter.event().name(event.name()).data(event, MediaType.APPLICATION_JSON);
  }

  private synchronized void close(SseEmitter emitter) {
    var subscriber = subscribers.remove(emitter);
    if (subscriber == null) {
      return;
    }
    subscriber.outbox().close();
    var hub = hubs.get(subscriber.target().workspaceId());
    if (hub == null) {
      return;
    }
    hub.remove(subscriber);
    if (hub.empty()) {
      hubs.remove(subscriber.target().workspaceId());
      close(hub.upstream);
    }
  }

  private void ended(UUID workspaceId, SessionStreamsHub expected) {
    ArrayList<SessionStreamsSubscriber> ended;
    synchronized (this) {
      if (hubs.get(workspaceId) != expected) {
        return;
      }
      hubs.remove(workspaceId);
      ended = expected.all();
      ended.forEach(s -> subscribers.remove(s.emitter()));
    }
    ended.forEach(s -> s.outbox().complete());
  }

  static void close(AutoCloseable upstream) {
    if (upstream == null) {
      return;
    }
    try {
      upstream.close();
    } catch (Exception _) {
      // Already closed; nothing is left to release.
    }
  }

  /** A removed collaborator's chat stays theirs, but they stop watching it. */
  @EventListener
  void accessEnded(WorkspaceAccessEnded ended) {
    ArrayList<SseEmitter> closing;
    synchronized (this) {
      closing =
          new ArrayList<>(
              subscribers.values().stream()
                  .filter(s -> s.target().workspaceId().equals(ended.workspaceId()))
                  .filter(s -> ended.userId().equals(s.userId()))
                  .map(SessionStreamsSubscriber::emitter)
                  .toList());
      closing.forEach(this::close);
    }
    closing.forEach(SseEmitter::complete);
  }

  @EventListener(ContextClosedEvent.class)
  void closeAll() {
    ArrayList<SessionStreamsHub> closing;
    synchronized (this) {
      closing = new ArrayList<>(hubs.values());
      hubs.clear();
      subscribers.clear();
    }
    closing.forEach(
        hub -> {
          close(hub.upstream);
          hub.all()
              .forEach(
                  s -> {
                    s.outbox().close();
                    s.emitter().complete();
                  });
        });
  }
}
