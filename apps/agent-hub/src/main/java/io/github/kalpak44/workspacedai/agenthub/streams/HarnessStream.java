package io.github.kalpak44.workspacedai.agenthub.streams;

import io.github.kalpak44.workspacedai.agenthub.control.FrameCodec.Frame;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.locks.ReentrantLock;
import tools.jackson.databind.JsonNode;

/** Independent credit waits and receive buffer; the connection reader never waits for a caller. */
public final class HarnessStream implements AutoCloseable {
  public static final int WINDOW = 262144;
  public static final int CHUNK = 32768;
  private final long id;
  private final String kind;
  private final StreamConnection connection;
  private final StreamProperties properties;
  private final CompletableFuture<JsonNode> head = new CompletableFuture<>();
  private final ArrayDeque<byte[]> incoming = new ArrayDeque<>();
  private final ReentrantLock writing = new ReentrantLock(true);
  private long sendCredit = WINDOW;
  private long receiveCredit = WINDOW;
  private long sent;
  private long received;
  private boolean sendingEnded;
  private boolean receivingEnded;
  private boolean finished;
  private StreamException failure;
  private volatile String socketReason = "";

  public String socketReason() {
    return socketReason;
  }

  HarnessStream(long id, String kind, StreamConnection connection, StreamProperties properties) {
    this.id = id;
    this.kind = kind;
    this.connection = connection;
    this.properties = properties;
  }

  public long id() {
    return id;
  }

  public String kind() {
    return kind;
  }

  void opened(JsonNode value) {
    synchronized (this) {
      if (finished) return;
      if (head.isDone() || !validHead(value)) {
        // Abort outside the monitor: sending must never invert the connection's read lock.
      } else {
        head.complete(value);
        return;
      }
    }
    abort(3);
  }

  private boolean validHead(JsonNode value) {
    if (!value.isObject()
        || !kind.equals(value.path("kind").asString())
        || value.has("method")
        || value.has("path")) return false;
    if (kind.equals("ws")) return value.path("protocol").isString() && !value.has("headers");
    var status = value.path("status");
    return status.isIntegralNumber()
        && status.canConvertToInt()
        && status.asInt() >= 200
        && status.asInt() <= 599
        && validHeaders(value.path("headers"));
  }

  private static boolean validHeaders(JsonNode headers) {
    if (!headers.isObject()) return false;
    for (var entry : headers.properties()) {
      if (!entry.getKey().matches("[!#$%&'*+.^_`|~0-9A-Za-z-]+") || !validValues(entry.getValue()))
        return false;
    }
    return true;
  }

  private static boolean validValues(JsonNode values) {
    if (!values.isArray()) return false;
    for (var value : values) {
      if (!value.isString() || value.asString().contains("\r") || value.asString().contains("\n"))
        return false;
    }
    return true;
  }

  public JsonNode awaitHead() {
    try {
      return head.get(properties.openTimeout().toNanos(), TimeUnit.NANOSECONDS);
    } catch (TimeoutException _) {
      abort(4);
      throw new StreamException(4, 504);
    } catch (InterruptedException _) {
      Thread.currentThread().interrupt();
      abort(1);
      throw new StreamException(1, 502);
    } catch (ExecutionException e) {
      throw (StreamException) e.getCause();
    }
  }

  void receive(byte[] bytes) {
    int error = 0;
    synchronized (this) {
      if (finished || receivingEnded || !head.isDone() || head.isCompletedExceptionally())
        error = 3;
      else if (kind.equals("ws") && bytes.length < 2) error = 3;
      else if (bytes.length > receiveCredit) error = 5;
      else {
        receiveCredit -= bytes.length;
        received += bytes.length;
        // Empty HTTP DATA has no semantic effect and must not grow the queue.
        if (bytes.length > 0) incoming.add(bytes);
        notifyAll();
      }
    }
    if (error != 0) abort(error);
  }

  /** A frame remains charged until the consumer has written or assembled it downstream. */
  public byte[] next() {
    long deadline = System.nanoTime() + properties.idleTimeout().toNanos();
    synchronized (this) {
      while (incoming.isEmpty() && !receivingEnded && failure == null) {
        if (!pause(deadline)) break;
      }
      if (!incoming.isEmpty()) return incoming.remove();
      if (failure != null) throw failure;
      if (receivingEnded) return null;
    }
    int code = Thread.currentThread().isInterrupted() ? 1 : 4;
    abort(code);
    throw new StreamException(code, code == 4 ? 504 : 502);
  }

  public void consumed(int bytes) {
    synchronized (this) {
      if (finished || receivingEnded) return;
      if (bytes <= 0 || receiveCredit + bytes > WINDOW) throw new IllegalArgumentException();
      receiveCredit += bytes;
    }
    connection.send(new Frame(4, id, ByteBuffer.allocate(4).putInt(bytes).array()));
  }

  public void send(byte[] bytes) {
    writing.lock();
    try {
      for (int offset = 0; offset < bytes.length; offset += CHUNK) {
        int length = Math.min(CHUNK, bytes.length - offset);
        acquire(length);
        var payload = new byte[length];
        System.arraycopy(bytes, offset, payload, 0, length);
        connection.send(new Frame(2, id, payload));
      }
    } finally {
      writing.unlock();
    }
  }

  private void acquire(int bytes) {
    long deadline = System.nanoTime() + properties.idleTimeout().toNanos();
    synchronized (this) {
      while (sendCredit < bytes && !finished && !sendingEnded) {
        if (!pause(deadline)) break;
      }
      if (failure != null) throw failure;
      if (!finished && !sendingEnded && sendCredit >= bytes) {
        sendCredit -= bytes;
        sent += bytes;
        return;
      }
    }
    int code = Thread.currentThread().isInterrupted() ? 1 : 4;
    abort(code);
    throw new StreamException(code, code == 4 ? 504 : 502);
  }

  // Called only under this stream's monitor; never under a connection-wide write lock.
  private boolean pause(long deadline) {
    long left = deadline - System.nanoTime();
    if (left <= 0) return false;
    try {
      TimeUnit.NANOSECONDS.timedWait(this, left);
      return true;
    } catch (InterruptedException _) {
      Thread.currentThread().interrupt();
      return false;
    }
  }

  void credit(long bytes) {
    synchronized (this) {
      if (finished) return;
      if (bytes > 0 && sendCredit + bytes <= 0xffffffffL) {
        sendCredit += bytes;
        notifyAll();
        return;
      }
    }
    abort(5);
  }

  public void endRequest() {
    writing.lock();
    try {
      synchronized (this) {
        if (finished || sendingEnded) return;
        sendingEnded = true;
      }
      connection.closeFrame(id, 0);
      completeIfEnded();
    } finally {
      writing.unlock();
    }
  }

  void closed(JsonNode value) {
    if (!validClose(value)) {
      abort(3);
      return;
    }
    int code = value.path("code").asInt();
    if (code == 0) {
      synchronized (this) {
        receivingEnded = true;
        notifyAll();
      }
      completeIfEnded();
    } else {
      if (code >= 1000) socketReason = value.path("reason").asString();
      fail(code, value.path("status").asInt(502));
    }
  }

  private boolean validClose(JsonNode value) {
    var codeNode = value.path("code");
    var reason = value.path("reason");
    if (!codeNode.isIntegralNumber()
        || !codeNode.canConvertToInt()
        || !reason.isString()
        || reason.asString().getBytes(StandardCharsets.UTF_8).length > 123) return false;
    int code = codeNode.asInt();
    return validCloseCode(code) && validStatus(value, code);
  }

  private boolean validCloseCode(int code) {
    if (code == 0) return kind.equals("http") && head.isDone();
    return code >= 1 && code <= 5 || kind.equals("ws") && socketCode(code);
  }

  private boolean validStatus(JsonNode value, int code) {
    if (!value.has("status")) return true;
    var status = value.path("status");
    return code == 2
        && !head.isDone()
        && status.isIntegralNumber()
        && status.canConvertToInt()
        && status.asInt() >= 400
        && status.asInt() <= 599;
  }

  public static boolean socketCode(int code) {
    return code >= 1000 && code <= 1003
        || code >= 1007 && code <= 1011
        || code >= 3000 && code <= 4999;
  }

  private void completeIfEnded() {
    synchronized (this) {
      if (finished || !sendingEnded || !receivingEnded) return;
      finished = true;
      notifyAll();
    }
    connection.finished(this, 0, sent, received);
  }

  public void abort(int code) {
    if (fail(code, code == 4 ? 504 : 502)) connection.closeFrame(id, code);
  }

  public void closeSocket(int code, String reason) {
    if (fail(code, 502)) connection.closeSocket(id, code, reason);
  }

  void disconnected() {
    fail(2, 502);
  }

  private boolean fail(int code, int status) {
    synchronized (this) {
      if (finished) return false;
      finished = true;
      failure = new StreamException(code, status);
      if (code < 1000) incoming.clear();
      head.completeExceptionally(failure);
      notifyAll();
    }
    connection.finished(this, code, sent, received);
    return true;
  }

  @Override
  public void close() {
    abort(1);
  }
}
