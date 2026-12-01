package io.github.kalpak44.workspacedai.agenthub.tunnel;

import java.time.Duration;
import java.util.Map;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.http.server.ServletServerHttpResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.BinaryMessage;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.AbstractWebSocketHandler;
import org.springframework.web.socket.server.HandshakeInterceptor;
import tools.jackson.databind.json.JsonMapper;

/**
 * The API's socket upgrades under {@code /api/v1/internal/vms/{vmId}/harness/**}, such as a
 * terminal's, relayed through one of the VM's tunnel workers. The upgrade completes only once the
 * supervisor has opened the harness's socket, so a refusal reaches the API as a status rather than
 * as a socket that closes at once.
 */
@Component
public class HarnessSocketHandler extends AbstractWebSocketHandler implements HandshakeInterceptor {

  static final String PROTOCOL = HarnessSocketHandler.class.getName() + ".protocol";
  private static final String RELAY = HarnessSocketHandler.class.getName() + ".relay";
  // The supervisor dials a socket on its own loopback, so this only waits out a stuck one.
  private static final Duration OPEN_TIMEOUT = Duration.ofSeconds(30);

  private final WorkerRouter router;
  private final Peers peers;
  private final JsonMapper json;
  private final StreamRouter streams;

  public HarnessSocketHandler(
      WorkerRouter router, Peers peers, JsonMapper json, StreamRouter streams) {
    this.router = router;
    this.peers = peers;
    this.json = json;
    this.streams = streams;
  }

  @Override
  public boolean beforeHandshake(
      ServerHttpRequest request,
      ServerHttpResponse response,
      WebSocketHandler handler,
      Map<String, Object> attributes) {
    var servlet = Handshakes.servlet(request);
    try {
      var target = HarnessTarget.of(servlet);
      var route = streams.route(target.vmId(), servlet);
      Opened opened;
      if (route.isPresent()) {
        var selected = route.get();
        if (selected.local() != null) {
          var stream =
              selected.local().open("ws", "GET", target.path(), ProxyHeaders.ofHandshake(servlet));
          var local = new StreamSocketRelay(stream, servlet);
          opened = new Opened(local, local.awaitOpen());
        } else {
          var through =
              peers.socket(selected.peer(), servlet).orElseThrow(TunnelException::notConnected);
          opened = new Opened(through, through.protocol());
        }
      } else {
        var head = json.createObjectNode().put("type", "ws").put("path", target.path());
        head.set("headers", json.valueToTree(ProxyHeaders.ofHandshake(servlet)));
        var local = new SocketRelay(json);
        opened =
            router.carry(
                target.vmId(),
                local,
                head,
                servlet,
                worker -> {
                  local.attach(worker);
                  return new Opened(local, awaitOpen(local));
                },
                peer ->
                    peers
                        .socket(peer, servlet)
                        .map(through -> new Opened(through, through.protocol())));
      }
      var relay = opened.relay();
      var protocol = opened.protocol();
      attributes.put(RELAY, relay);
      // afterHandshake is not handed the attributes, and the handshake handler reads it here.
      servlet.setAttribute(RELAY, relay);
      servlet.setAttribute(PROTOCOL, protocol);
      return true;
    } catch (TunnelException e) {
      if (e.noWorker()) {
        response.getHeaders().add(TunnelException.NO_WORKER, "1");
      }
      Handshakes.refuse(request, response, json, e.status(), e.getMessage());
      return false;
    }
  }

  private static String awaitOpen(SocketRelay relay) {
    try {
      return relay.awaitOpen(OPEN_TIMEOUT);
    } catch (TunnelException e) {
      relay.abandon();
      throw e;
    }
  }

  /** An upgrade that failed after the worker was taken would otherwise hold it for good. */
  @Override
  public void afterHandshake(
      ServerHttpRequest request,
      ServerHttpResponse response,
      WebSocketHandler handler,
      Exception exception) {
    var upgraded =
        exception == null
            && response instanceof ServletServerHttpResponse servlet
            && servlet.getServletResponse().getStatus() == 101;
    if (!upgraded && Handshakes.servlet(request).getAttribute(RELAY) instanceof Relay relay) {
      relay.abandon();
    }
  }

  @Override
  public void afterConnectionEstablished(WebSocketSession session) {
    Handshakes.neverIdle(session);
    relay(session).bind(session);
  }

  @Override
  protected void handleTextMessage(WebSocketSession session, TextMessage message) {
    relay(session).fromApi(message);
  }

  @Override
  protected void handleBinaryMessage(WebSocketSession session, BinaryMessage message) {
    relay(session).fromApi(message);
  }

  @Override
  public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
    relay(session).apiClosed(status);
  }

  /** Parts as they arrive, so a large message costs only its own size, never a fixed buffer. */
  @Override
  public boolean supportsPartialMessages() {
    return true;
  }

  private record Opened(Relay relay, String protocol) {}

  private static Relay relay(WebSocketSession session) {
    return (Relay) session.getAttributes().get(RELAY);
  }
}
