package io.github.kalpak44.workspacedai.agenthub.tunnel;

import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.springframework.web.socket.CloseStatus;
import tools.jackson.databind.JsonNode;

/**
 * What the worker sends, queued for the request thread: control messages as JSON, payload as byte
 * arrays, and {@link #CLOSED} when the socket goes. The bound holds a fast harness back to the pace
 * of a slow caller, by holding up the worker socket's reads.
 */
final class HarnessProxyControllerExchange implements WorkerListener {

  static final Object CLOSED = new Object();

  final BlockingQueue<Object> received = new LinkedBlockingQueue<>(64);

  volatile boolean done;

  boolean socketClosed;

  @Override
  public void control(JsonNode message) {
    put(message);
  }

  @Override
  public void payload(ByteBuffer part, boolean last) {
    var bytes = new byte[part.remaining()];
    part.get(bytes);
    put(bytes);
  }

  @Override
  public void closed(CloseStatus status) {
    put(CLOSED);
  }

  /**
   * @param timeout null to wait for as long as it takes
   * @return null when nothing came in time, or the exchange is over
   */
  Object next(Duration timeout) {
    try {
      var next =
          timeout == null
              ? received.take()
              : received.poll(timeout.toMillis(), TimeUnit.MILLISECONDS);
      socketClosed = next == CLOSED;
      return socketClosed ? null : next;
    } catch (InterruptedException _) {
      Thread.currentThread().interrupt();
      return null;
    }
  }

  /** Stops queueing, so a socket thread waiting for room is let go. */
  void finish() {
    done = true;
    received.clear();
  }

  // Gives up once the request thread has stopped reading, so a full queue cannot hang the socket.
  void put(Object item) {
    try {
      while (!done && !received.offer(item, 1, TimeUnit.SECONDS)) {
        // Still reading; wait for room.
      }
    } catch (InterruptedException _) {
      Thread.currentThread().interrupt();
    }
  }
}
