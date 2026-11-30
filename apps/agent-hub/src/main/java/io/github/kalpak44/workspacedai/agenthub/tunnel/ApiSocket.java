package io.github.kalpak44.workspacedai.agenthub.tunnel;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.locks.ReentrantLock;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.WebSocketMessage;
import org.springframework.web.socket.WebSocketSession;

/**
 * The API's end of a relayed socket. It does not exist until the upgrade completes, which is after
 * the far end has opened, so what is sent to it meanwhile waits here.
 */
final class ApiSocket {

  // What may wait for the API's socket, which only takes a moment to complete.
  private static final int MAX_PENDING = 16 * 1024 * 1024;

  private final ReentrantLock lock = new ReentrantLock();
  private final List<WebSocketMessage<?>> pending = new ArrayList<>();
  private int pendingBytes;
  private WebSocketSession api;
  private CloseStatus pendingClose;

  /** The API's socket is established: hands it everything sent so far. */
  void bind(WebSocketSession session) {
    lock.lock();
    try {
      api = session;
      for (var message : pending) {
        deliver(message);
      }
      pending.clear();
      if (pendingClose != null) {
        shut(pendingClose);
      }
    } finally {
      lock.unlock();
    }
  }

  void send(WebSocketMessage<?> message) {
    lock.lock();
    try {
      if (api == null) {
        pendingBytes += message.getPayloadLength();
        if (pendingBytes > MAX_PENDING) {
          pending.clear();
          pendingClose = CloseStatus.TOO_BIG_TO_PROCESS;
          return;
        }
        if (pendingClose == null) {
          pending.add(message);
        }
      } else {
        deliver(message);
      }
    } finally {
      lock.unlock();
    }
  }

  void close(CloseStatus status) {
    lock.lock();
    try {
      if (api == null) {
        pendingClose = status;
      } else {
        shut(status);
      }
    } finally {
      lock.unlock();
    }
  }

  private void deliver(WebSocketMessage<?> message) {
    try {
      api.sendMessage(message);
    } catch (IOException _) {
      shut(CloseStatus.SERVER_ERROR);
    }
  }

  private void shut(CloseStatus status) {
    try {
      api.close(status);
    } catch (IOException _) {
      // Already gone.
    }
  }
}
