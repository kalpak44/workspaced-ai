package io.github.kalpak44.workspacedai.agenthub.streams;

import static org.assertj.core.api.Assertions.*;

import io.github.kalpak44.workspacedai.agenthub.control.FrameCodec.Frame;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.Test;

class StreamWriterTest {
  @Test
  void controlTakesPriorityAndReadyStreamsEachGetATurn() throws Exception {
    var started = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var order = new CopyOnWriteArrayList<Long>();
    var writer = blockedWriter(started, release, order);
    var first = send(writer, 2, 2);
    assertThat(started.await(10, TimeUnit.SECONDS)).isTrue();
    try {
      var second = send(writer, 2, 4);
      Awaitility.await().atMost(Duration.ofSeconds(10)).until(() -> writer.queued() == 1);
      var third = send(writer, 2, 6);
      Awaitility.await().atMost(Duration.ofSeconds(10)).until(() -> writer.queued() == 2);
      var control = send(writer, 0, 0);
      Awaitility.await().atMost(Duration.ofSeconds(10)).until(() -> writer.queued() == 3);
      release.countDown();
      CompletableFuture.allOf(first, second, third, control).get(10, TimeUnit.SECONDS);
      assertThat(order).containsExactly(2L, 0L, 4L, 6L);
    } finally {
      release.countDown();
      writer.close();
    }
  }

  @Test
  void disconnectWakesQueuedSendersAndRejectsFutureWrites() throws Exception {
    var started = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var writer = blockedWriter(started, release, new CopyOnWriteArrayList<>());
    var first = send(writer, 2, 2);
    assertThat(started.await(10, TimeUnit.SECONDS)).isTrue();
    try {
      var second = send(writer, 2, 4);
      Awaitility.await().atMost(Duration.ofSeconds(10)).until(() -> writer.queued() == 1);
      writer.close();
      assertThatThrownBy(() -> second.get(1, TimeUnit.SECONDS))
          .hasCauseInstanceOf(IllegalStateException.class);
      assertThatThrownBy(() -> writer.send(new Frame(2, 6, new byte[1])))
          .isInstanceOf(IllegalStateException.class);
    } finally {
      release.countDown();
      first.get(10, TimeUnit.SECONDS);
    }
  }

  private static StreamWriter blockedWriter(
      CountDownLatch started, CountDownLatch release, List<Long> order) {
    return new StreamWriter(
        128,
        frame -> {
          order.add(frame.stream());
          if (frame.stream() != 2) return;
          started.countDown();
          try {
            if (!release.await(5, TimeUnit.SECONDS))
              throw new IllegalStateException("test send timed out");
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
          }
        });
  }

  private static CompletableFuture<Void> send(StreamWriter writer, int type, long stream) {
    var done = new CompletableFuture<Void>();
    Thread.ofPlatform()
        .daemon()
        .start(
            () -> {
              try {
                writer.send(new Frame(type, stream, new byte[1]));
                done.complete(null);
              } catch (Throwable failure) {
                done.completeExceptionally(failure);
              }
            });
    return done;
  }
}
