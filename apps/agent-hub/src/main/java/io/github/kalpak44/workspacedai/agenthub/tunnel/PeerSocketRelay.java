package io.github.kalpak44.workspacedai.agenthub.tunnel;

import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.net.http.WebSocketHandshakeException;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.web.socket.BinaryMessage;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;

/**
 * One of the API's sockets relayed through the peer that holds the VM's worker. The peer relays it
 * on to the harness as if the API had called it, so this side only passes messages and closes.
 */
final class PeerSocketRelay implements Relay, WebSocket.Listener {

  // The peer waits for a worker and then for the harness's socket before it answers the upgrade.
  private static final Duration OPEN_TIMEOUT = Duration.ofSeconds(45);
  private static final int MAX_MESSAGE = 16 * 1024 * 1024;
  private static final Duration SEND_TIMEOUT = Duration.ofSeconds(30);

  private final ApiSocket api = new ApiSocket();
  // The JDK's socket refuses a send while the one before it is still in flight.
  private final ReentrantLock sending = new ReentrantLock();
  // Each is only touched by the peer socket's own callbacks, one at a time.
  private final StringBuilder text = new StringBuilder();
  private final ByteArrayOutputStream binary = new ByteArrayOutputStream();
  private final AtomicReference<WebSocket> peer = new AtomicReference<>();

  private PeerSocketRelay() {}

  /**
   * @return empty when the peer had no worker after all
   * @throws TunnelException with the peer's own status when it refuses the upgrade otherwise
   */
  static Optional<PeerSocketRelay> open(
      HttpClient http,
      URI uri,
      Map<String, List<String>> headers,
      List<String> protocols,
      Duration connectTimeout) {
    var relay = new PeerSocketRelay();
    var builder = http.newWebSocketBuilder().connectTimeout(connectTimeout);
    headers.forEach((name, values) -> values.forEach(value -> header(builder, name, value)));
    if (!protocols.isEmpty()) {
      builder.subprotocols(
          protocols.getFirst(), protocols.subList(1, protocols.size()).toArray(String[]::new));
    }
    var opening = builder.buildAsync(uri, relay);
    try {
      relay.peer.set(opening.get(OPEN_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS));
      return Optional.of(relay);
    } catch (ExecutionException e) {
      if (e.getCause() instanceof WebSocketHandshakeException refused) {
        var status = refused.getResponse().statusCode();
        if (Peers.noWorker(status, refused.getResponse().headers())) {
          return Optional.empty();
        }
        throw new TunnelException(
            HttpStatusCode.valueOf(status >= 400 && status <= 599 ? status : 502),
            "the harness socket could not be opened");
      }
      throw TunnelException.dropped("the instance holding the harness connection is unreachable");
    } catch (TimeoutException _) {
      abandon(opening);
      throw new TunnelException(HttpStatus.GATEWAY_TIMEOUT, "the harness socket did not open");
    } catch (InterruptedException _) {
      abandon(opening);
      Thread.currentThread().interrupt();
      throw TunnelException.dropped("interrupted opening the harness socket");
    }
  }

  // An open that completes after it was given up on would leave a socket nobody reads.
  private static void abandon(CompletableFuture<WebSocket> opening) {
    opening.thenAccept(WebSocket::abort);
  }

  private static void header(WebSocket.Builder builder, String name, String value) {
    try {
      builder.header(name, value);
    } catch (IllegalArgumentException _) {
      // One the JDK sets itself; the peer gets its own.
    }
  }

  /** The subprotocol the harness chose, empty for none. */
  String protocol() {
    return peer().getSubprotocol();
  }

  // --- From the peer -----------------------------------------------------------------------

  @Override
  public void onOpen(WebSocket socket) {
    socket.request(1);
  }

  @Override
  public CompletionStage<?> onText(WebSocket socket, CharSequence data, boolean last) {
    if (text.length() + data.length() > MAX_MESSAGE) {
      text.setLength(0);
      api.close(CloseStatus.TOO_BIG_TO_PROCESS);
      socket.abort();
      return CompletableFuture.completedFuture(null);
    }
    text.append(data);
    if (last) {
      api.send(new TextMessage(text.toString()));
      text.setLength(0);
    }
    socket.request(1);
    return CompletableFuture.completedFuture(null);
  }

  @Override
  public CompletionStage<?> onBinary(WebSocket socket, ByteBuffer data, boolean last) {
    if (binary.size() + data.remaining() > MAX_MESSAGE) {
      binary.reset();
      api.close(CloseStatus.TOO_BIG_TO_PROCESS);
      socket.abort();
      return CompletableFuture.completedFuture(null);
    }
    var bytes = new byte[data.remaining()];
    data.get(bytes);
    binary.writeBytes(bytes);
    if (last) {
      api.send(new BinaryMessage(binary.toByteArray()));
      binary.reset();
    }
    socket.request(1);
    return CompletableFuture.completedFuture(null);
  }

  @Override
  public CompletionStage<?> onClose(WebSocket socket, int code, String reason) {
    api.close(SocketRelay.closeStatus(code, reason));
    return null;
  }

  @Override
  public void onError(WebSocket socket, Throwable error) {
    api.close(CloseStatus.SERVER_ERROR.withReason("the harness connection closed"));
  }

  // --- From the API ------------------------------------------------------------------------

  @Override
  public void bind(WebSocketSession session) {
    api.bind(session);
  }

  @Override
  public void abandon() {
    peer().abort();
  }

  @Override
  public void fromApi(TextMessage part) {
    send(() -> peer().sendText(part.getPayload(), part.isLast()));
  }

  @Override
  public void fromApi(BinaryMessage part) {
    var bytes = new byte[part.getPayloadLength()];
    part.getPayload().get(bytes);
    send(() -> peer().sendBinary(ByteBuffer.wrap(bytes), part.isLast()));
  }

  /** Passes the close on, then lets the peer socket go without waiting for its reply. */
  @Override
  public void apiClosed(CloseStatus status) {
    var close = SocketRelay.closeStatus(status.getCode(), nonNull(status.getReason()));
    // The JDK sends only a normal closure or an application code.
    var code = close.getCode() == 1000 || close.getCode() >= 3000 ? close.getCode() : 1000;
    sending.lock();
    try {
      peer().sendClose(code, close.getReason()).orTimeout(5, TimeUnit.SECONDS).join();
    } catch (CompletionException | IllegalStateException _) {
      // Already gone, which ends it all the same.
    } finally {
      sending.unlock();
      peer().abort();
    }
  }

  // Bounded, so a peer that stops reading cannot hold the API's socket thread for good.
  private void send(Supplier<CompletableFuture<WebSocket>> message) {
    sending.lock();
    try {
      message.get().orTimeout(SEND_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS).join();
    } catch (CompletionException | IllegalStateException _) {
      api.close(CloseStatus.SERVER_ERROR.withReason("the harness connection closed"));
      peer().abort();
    } finally {
      sending.unlock();
    }
  }

  private static String nonNull(String reason) {
    return reason == null ? "" : reason;
  }

  private WebSocket peer() {
    return peer.get();
  }
}
