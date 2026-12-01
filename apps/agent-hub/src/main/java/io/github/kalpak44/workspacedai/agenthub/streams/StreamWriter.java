package io.github.kalpak44.workspacedai.agenthub.streams;

import io.github.kalpak44.workspacedai.agenthub.control.FrameCodec.Frame;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/** Prioritizes control traffic; competing streams yield after every DATA frame. */
final class StreamWriter {
  private static final long WAIT_NANOS = Duration.ofSeconds(2).toNanos();
  private final ArrayDeque<Object> priority = new ArrayDeque<>();
  private final ArrayDeque<Object> data = new ArrayDeque<>();
  private final Consumer<Frame> sender;
  private final int limit;
  private boolean writing;
  private boolean closed;

  StreamWriter(int maxStreams, Consumer<Frame> sender) {
    this.sender = sender;
    limit = maxStreams * 2 + 64;
  }

  void send(Frame frame) {
    var ticket = new Object();
    var queue = frame.type() == 2 ? data : priority;
    enter(queue, ticket);
    try {
      sender.accept(frame);
    } finally {
      synchronized (this) {
        writing = false;
        notifyAll();
      }
    }
  }

  private synchronized void enter(ArrayDeque<Object> queue, Object ticket) {
    if (closed || queued() >= limit) throw new IllegalStateException("control writer unavailable");
    queue.addLast(ticket);
    long deadline = System.nanoTime() + WAIT_NANOS;
    boolean interrupted = false;
    try {
      while (!closed && (writing || next() != ticket)) {
        long left = deadline - System.nanoTime();
        if (left <= 0) throw new IllegalStateException("control writer timed out");
        try {
          TimeUnit.NANOSECONDS.timedWait(this, left);
        } catch (InterruptedException _) {
          // Finish this bounded send; interruption must not disconnect unrelated streams.
          interrupted = true;
        }
      }
      if (closed) throw new IllegalStateException("control writer closed");
      writing = true;
    } finally {
      queue.remove(ticket);
      notifyAll();
      if (interrupted) Thread.currentThread().interrupt();
    }
  }

  private Object next() {
    return priority.isEmpty() ? data.peekFirst() : priority.peekFirst();
  }

  synchronized int queued() {
    return priority.size() + data.size();
  }

  synchronized void close() {
    closed = true;
    notifyAll();
  }
}
