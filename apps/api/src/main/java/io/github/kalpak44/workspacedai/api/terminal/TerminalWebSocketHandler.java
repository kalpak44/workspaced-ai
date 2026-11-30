package io.github.kalpak44.workspacedai.api.terminal;

import io.github.kalpak44.workspacedai.api.auth.UserRepository;
import io.github.kalpak44.workspacedai.api.runtime.WorkspaceTerminal;
import io.github.kalpak44.workspacedai.api.workspace.WorkspaceAccessEnded;
import java.io.IOException;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jspecify.annotations.NonNull;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.BinaryMessage;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.AbstractWebSocketHandler;
import org.springframework.web.socket.handler.ConcurrentWebSocketSessionDecorator;

/** Bridges one browser WebSocket to one OpenCode V2 PTY. */
@Component
public class TerminalWebSocketHandler extends AbstractWebSocketHandler {

  static final Pattern WORKSPACE =
      Pattern.compile("/workspaces/([^/]+)/terminals/(pty[A-Za-z0-9_-]{1,200})/connect$");
  static final Pattern RESIZE = Pattern.compile("resize:(\\d+):(\\d+)");
  static final int MAX_DIMENSION = 1000;

  private final TerminalService service;
  private final UserRepository users;
  private final Map<String, WorkspaceTerminal> terminals = new ConcurrentHashMap<>();
  private final Map<String, TerminalWebSocketHandlerOwner> owners = new ConcurrentHashMap<>();

  public TerminalWebSocketHandler(TerminalService service, UserRepository users) {
    this.service = service;
    this.users = users;
  }

  @Override
  public void afterConnectionEstablished(@NonNull WebSocketSession raw) {
    var session = new ConcurrentWebSocketSessionDecorator(raw, 10_000, 1_048_576);
    try {
      if (!(raw.getPrincipal() instanceof JwtAuthenticationToken token)) {
        throw new IllegalArgumentException("a signed-in session is required");
      }
      var match = terminalPath(session);
      var id = UUID.fromString(match.group(1));
      var terminal =
          service.connect(
              id,
              match.group(2),
              new TerminalWebSocketHandlerSocketOutput(session),
              () -> close(session, CloseStatus.NORMAL.withReason("shell exited")));
      if (session.isOpen()) {
        terminals.put(session.getId(), terminal);
        owners.put(
            session.getId(),
            new TerminalWebSocketHandlerOwner(
                id,
                UUID.fromString(Objects.requireNonNull(token.getToken().getSubject())),
                session,
                token.getToken().getIssuedAt(),
                token.getToken().getExpiresAt()));
        authorized(session.getId());
      } else {
        terminal.close();
      }
    } catch (RuntimeException e) {
      close(session, CloseStatus.SERVER_ERROR.withReason(safeReason(e)));
    }
  }

  @Override
  protected void handleBinaryMessage(WebSocketSession session, @NonNull BinaryMessage message)
      throws IOException {
    var terminal = terminals.get(session.getId());
    if (terminal == null || !authorized(session.getId())) {
      return;
    }
    var payload = message.getPayload();
    var bytes = new byte[payload.remaining()];
    payload.get(bytes);
    terminal.input(bytes);
  }

  @Override
  protected void handleTextMessage(WebSocketSession session, TextMessage message) {
    var terminal = terminals.get(session.getId());
    var resize = RESIZE.matcher(message.getPayload());
    if (terminal == null || !resize.matches() || !authorized(session.getId())) {
      return;
    }
    if (resize.group(1).length() > 4 || resize.group(2).length() > 4) {
      return;
    }
    var columns = Integer.parseInt(resize.group(1));
    var rows = Integer.parseInt(resize.group(2));
    if (columns > 0 && rows > 0 && columns <= MAX_DIMENSION && rows <= MAX_DIMENSION) {
      terminal.resize(columns, rows);
    }
  }

  @Override
  public void afterConnectionClosed(WebSocketSession session, @NonNull CloseStatus status) {
    owners.remove(session.getId());
    var terminal = terminals.remove(session.getId());
    if (terminal != null) {
      terminal.close();
    }
  }

  /** A removed collaborator's shell is cut at once, not when they next close the tab. */
  @EventListener
  void accessEnded(WorkspaceAccessEnded ended) {
    owners.values().stream()
        .filter(o -> o.workspaceId().equals(ended.workspaceId()))
        .filter(o -> o.userId().equals(ended.userId()))
        .forEach(o -> close(o.session(), CloseStatus.POLICY_VIOLATION.withReason("access ended")));
  }

  /** Each instance checks its own sockets, including revocations committed on another pod. */
  @Scheduled(fixedDelayString = "${workspaced.terminals.auth-check-interval:PT5S}")
  void checkSessions() {
    owners.keySet().forEach(this::authorized);
  }

  // Also checked before input, so a revoked token cannot send commands between sweeps.
  private boolean authorized(String socketId) {
    var owner = owners.get(socketId);
    if (owner == null) return false;
    boolean valid;
    try {
      valid =
          owner.issuedAt() != null
              && owner.expiresAt() != null
              && owner.expiresAt().isAfter(Instant.now())
              && users
                  .findAccessById(owner.userId())
                  .filter(access -> !owner.issuedAt().isBefore(access.getSessionsValidAfter()))
                  .isPresent();
    } catch (RuntimeException _) {
      valid = false;
    }
    if (!valid) {
      close(owner.session(), CloseStatus.POLICY_VIOLATION.withReason("session ended"));
      afterConnectionClosed(owner.session(), CloseStatus.POLICY_VIOLATION);
    }
    return valid;
  }

  @Override
  public void handleTransportError(
      @NonNull WebSocketSession session, @NonNull Throwable exception) {
    close(session, CloseStatus.SERVER_ERROR);
  }

  static Matcher terminalPath(WebSocketSession session) {
    var uri = session.getUri();
    var match = WORKSPACE.matcher(uri == null ? "" : uri.getPath());
    if (!match.find()) {
      throw new IllegalArgumentException("invalid terminal path");
    }
    return match;
  }

  static String safeReason(RuntimeException error) {
    var reason = error.getMessage() == null ? "terminal unavailable" : error.getMessage();
    return reason.substring(0, Math.min(reason.length(), 100));
  }

  static void close(WebSocketSession session, CloseStatus status) {
    try {
      if (session.isOpen()) {
        session.close(status);
      }
    } catch (IOException _) {
      // The connection is already unusable, so there is nothing more to send it.
    }
  }
}
