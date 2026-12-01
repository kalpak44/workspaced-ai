package io.github.kalpak44.workspacedai.agenthub.streams;

import static org.assertj.core.api.Assertions.*;

import io.github.kalpak44.workspacedai.agenthub.control.FrameCodec.Frame;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.json.JsonMapper;

class StreamConnectionTest {
  private static final JsonMapper JSON = JsonMapper.builder().build();
  private final LinkedBlockingQueue<Frame> sent = new LinkedBlockingQueue<>();
  private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
  private final StreamConnection connection = connection(128, Duration.ofSeconds(2));

  private StreamConnection connection(int limit, Duration timeout) {
    return new StreamConnection(
        JSON, meters, new StreamProperties(limit, timeout, timeout), sent::add);
  }

  private HarnessStream open() {
    var stream = connection.open("http", "POST", "/api/session", Map.of());
    respond(stream);
    return stream;
  }

  private void respond(HarnessStream stream) {
    connection.receive(
        new Frame(
            1,
            stream.id(),
            JSON.writeValueAsBytes(
                Map.of(
                    "kind",
                    "http",
                    "status",
                    201,
                    "headers",
                    Map.of("X-Test", List.of("a", "b"))))));
  }

  private void close(HarnessStream stream, int code) {
    connection.receive(
        new Frame(3, stream.id(), JSON.writeValueAsBytes(Map.of("code", code, "reason", ""))));
  }

  @Test
  void streamsUseEvenUniqueIdsPreserveHeadsAndHalfCloseWithoutReleasingTheConnection() {
    var stream = open();
    assertThat(stream.awaitHead().path("status").asInt()).isEqualTo(201);
    stream.send(new byte[] {1, 2});
    stream.endRequest();
    assertThat(connection.active()).isEqualTo(1);
    connection.receive(new Frame(2, stream.id(), new byte[] {3, 4}));
    close(stream, 0);
    assertThat(stream.next()).containsExactly(3, 4);
    assertThat(stream.next()).isNull();
    assertThat(connection.active()).isZero();
    stream.close();
    assertThat(open().id()).isEqualTo(4);
    assertThat(sent.stream().map(Frame::type)).containsExactly(1, 2, 3, 1);
    assertThat(meters.get("agent.hub.streams.bytes").tag("direction", "in").summary().totalAmount())
        .isEqualTo(2);
  }

  @Test
  void stalledUploadDoesNotBlockAnotherStreamAndWindowResumesIt() throws Exception {
    var large = open();
    large.send(new byte[HarnessStream.WINDOW]);
    var entered = new CountDownLatch(1);
    var upload =
        CompletableFuture.runAsync(
            () -> {
              entered.countDown();
              large.send(new byte[32]);
            });
    assertThat(entered.await(1, TimeUnit.SECONDS)).isTrue();
    var small = open();
    small.send(new byte[] {9});
    small.endRequest();
    close(small, 0);
    assertThat(upload).isNotDone();
    connection.receive(new Frame(4, large.id(), ByteBuffer.allocate(4).putInt(32).array()));
    upload.get(2, TimeUnit.SECONDS);
    large.close();
    assertThat(connection.active()).isZero();
  }

  @Test
  void buffersOnlyAdvertisedCreditAndReturnsItOnlyAfterConsumption() {
    var stream = open();
    for (int i = 0; i < 8; i++) connection.receive(new Frame(2, stream.id(), new byte[32768]));
    assertThat(sent.stream().filter(f -> f.type() == 4)).isEmpty();
    byte[] data = stream.next();
    assertThat(sent.stream().filter(f -> f.type() == 4)).isEmpty();
    stream.consumed(data.length);
    assertThat(sent.stream().filter(f -> f.type() == 4).findFirst().orElseThrow().payload())
        .isEqualTo(ByteBuffer.allocate(4).putInt(32768).array());
    connection.receive(new Frame(2, stream.id(), new byte[32768]));
    connection.receive(new Frame(2, stream.id(), new byte[] {1}));
    assertThatThrownBy(stream::next)
        .isInstanceOf(StreamException.class)
        .extracting(e -> ((StreamException) e).code())
        .isEqualTo(5);
    assertThat(connection.active()).isZero();
  }

  @Test
  void hundredStreamsAndHundredMegabyteDownloadKeepASmallTerminalExchangeResponsive()
      throws Exception {
    var streams = new ArrayList<HarnessStream>();
    for (int i = 0; i < 99; i++) streams.add(open());
    var terminal = connection.open("ws", "GET", "/pty", Map.of());
    connection.receive(
        new Frame(1, terminal.id(), JSON.writeValueAsBytes(Map.of("kind", "ws", "protocol", ""))));
    assertThat(connection.active()).isEqualTo(100);
    var download = streams.getFirst();
    var consumed = new AtomicLong();
    var credit = new Semaphore(HarnessStream.WINDOW);
    var fullWindow = new CountDownLatch(1);
    var halfway = new CountDownLatch(1);
    var resume = new CountDownLatch(1);
    var producer =
        CompletableFuture.runAsync(
            () -> {
              var chunk = new byte[HarnessStream.CHUNK];
              try {
                for (int i = 0; i < 3200; i++) {
                  if (!credit.tryAcquire(chunk.length, 5, TimeUnit.SECONDS))
                    throw new AssertionError("download credit was not returned");
                  connection.receive(new Frame(2, download.id(), chunk));
                  if (i == 7) fullWindow.countDown();
                  if (i == 1599) {
                    halfway.countDown();
                    if (!resume.await(5, TimeUnit.SECONDS))
                      throw new AssertionError("terminal did not finish");
                  }
                }
              } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError(e);
              }
            });
    try {
      assertThat(fullWindow.await(3, TimeUnit.SECONDS)).isTrue();
      connection.receive(new Frame(2, terminal.id(), new byte[] {1, 1, 'o', 'k'}));
      assertThat(terminal.next()).containsExactly(1, 1, 'o', 'k');
      terminal.consumed(4);
      // A stalled download cannot prevent another stream progressing in either direction.
      terminal.send(new byte[] {1, 1, 'x'});
      var consumer =
          CompletableFuture.runAsync(
              () -> {
                for (int i = 0; i < 3200; i++) {
                  byte[] bytes = download.next();
                  consumed.addAndGet(bytes.length);
                  download.consumed(bytes.length);
                  credit.release(bytes.length);
                }
              });
      assertThat(halfway.await(5, TimeUnit.SECONDS)).isTrue();
      assertThat(producer).isNotDone();
      for (int i = 0; i < 10; i++) {
        connection.receive(new Frame(2, terminal.id(), new byte[] {1, 1, 'x'}));
        assertThat(terminal.next()).containsExactly(1, 1, 'x');
        terminal.consumed(3);
        terminal.send(new byte[] {1, 1, 'y'});
      }
      var small = streams.get(1);
      small.send(new byte[] {9});
      small.endRequest();
      connection.receive(new Frame(2, small.id(), new byte[] {8}));
      close(small, 0);
      assertThat(small.next()).containsExactly(8);
      assertThat(small.next()).isNull();
      resume.countDown();
      CompletableFuture.allOf(producer, consumer).get(10, TimeUnit.SECONDS);
      assertThat(consumed.get()).isEqualTo(100L * 1024 * 1024);
    } finally {
      resume.countDown();
    }
    streams.forEach(HarnessStream::close);
    terminal.closeSocket(1000, "");
    assertThat(connection.active()).isZero();
  }

  @Test
  void capsLiveStreamsButNeverReusesCompletedIds() {
    var limited = connection(1, Duration.ofSeconds(1));
    var stream = limited.open("http", "GET", "/", Map.of());
    assertThatThrownBy(() -> limited.open("http", "GET", "/", Map.of()))
        .isInstanceOf(StreamException.class);
    stream.close();
    assertThat(limited.open("http", "GET", "/", Map.of()).id()).isEqualTo(4);
  }

  @Test
  void cancellationWakesCreditWaitersAndTransportLossWakesReaders() throws Exception {
    var stream = open();
    stream.send(new byte[HarnessStream.WINDOW]);
    var writer = CompletableFuture.runAsync(() -> stream.send(new byte[] {1}));
    stream.close();
    assertThatThrownBy(() -> writer.get(2, TimeUnit.SECONDS))
        .hasCauseInstanceOf(StreamException.class);
    var second = open();
    var reader = CompletableFuture.supplyAsync(second::next);
    connection.disconnected();
    assertThatThrownBy(() -> reader.get(2, TimeUnit.SECONDS))
        .hasCauseInstanceOf(StreamException.class);
    assertThat(connection.active()).isZero();
    assertThatThrownBy(() -> connection.open("http", "GET", "/", Map.of()))
        .isInstanceOf(StreamException.class);
  }

  @Test
  void openIdleAndCreditWaitsTimeoutWithCleanClose() {
    var fast = connection(3, Duration.ofMillis(20));
    var opening = fast.open("http", "GET", "/", Map.of());
    assertThatThrownBy(opening::awaitHead).isInstanceOf(StreamException.class);
    var reader = fast.open("http", "GET", "/", Map.of());
    fast.receive(
        new Frame(
            1,
            reader.id(),
            JSON.writeValueAsBytes(Map.of("kind", "http", "status", 200, "headers", Map.of()))));
    assertThatThrownBy(reader::next).isInstanceOf(StreamException.class);
    var writer = fast.open("http", "GET", "/", Map.of());
    writer.send(new byte[HarnessStream.WINDOW]);
    assertThatThrownBy(() -> writer.send(new byte[] {1})).isInstanceOf(StreamException.class);
    assertThat(
            sent.stream()
                .filter(f -> f.type() == 3)
                .map(f -> JSON.readTree(f.payload()).path("code").asInt()))
        .containsExactly(4, 4, 4);
    assertThat(fast.active()).isZero();
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "{}",
        "[]",
        "{\"kind\":\"ws\",\"protocol\":\"\"}",
        "{\"kind\":\"http\",\"status\":199,\"headers\":{}}",
        "{\"kind\":\"http\",\"status\":200,\"headers\":{\"x\":[\"bad\\r\\nvalue\"]}}",
        "{\"kind\":\"http\",\"status\":200,\"headers\":{\"x\":\"bad\"}}"
      })
  void malformedHeadsAreStreamErrors(String head) {
    var stream = connection.open("http", "GET", "/", Map.of());
    connection.receive(new Frame(1, stream.id(), head.getBytes()));
    assertThatThrownBy(stream::awaitHead).isInstanceOf(StreamException.class);
    assertThat(connection.active()).isZero();
  }

  @ParameterizedTest
  @ValueSource(longs = {0, 4294967295L})
  void zeroOrOverflowingWindowIsAFlowControlError(long credit) {
    var stream = open();
    connection.receive(
        new Frame(4, stream.id(), ByteBuffer.allocate(4).putInt((int) credit).array()));
    assertThatThrownBy(stream::next).isInstanceOf(StreamException.class);
    assertThat(JSON.readTree(new ArrayList<>(sent).getLast().payload()).path("code").asInt())
        .isEqualTo(5);
  }

  @Test
  void unknownStreamsAreRejectedAndLateWindowAndCloseAreIgnored() {
    connection.receive(new Frame(2, 17, new byte[] {1}));
    assertThat(sent.remove().stream()).isEqualTo(17);
    var stream = open();
    stream.close();
    int count = sent.size();
    close(stream, 0);
    connection.receive(new Frame(4, stream.id(), ByteBuffer.allocate(4).putInt(1).array()));
    assertThat(sent).hasSize(count);
    connection.receive(new Frame(2, stream.id(), new byte[] {1}));
    assertThat(sent).hasSize(count + 1);
  }

  @Test
  void duplicateHeadAndDataBeforeHeadAbortOnlyThatStream() {
    var stream = open();
    respond(stream);
    assertThat(connection.active()).isZero();
    var unopened = connection.open("http", "GET", "/", Map.of());
    connection.receive(new Frame(2, unopened.id(), new byte[] {1}));
    assertThatThrownBy(unopened::awaitHead).isInstanceOf(StreamException.class);
    assertThat(open().awaitHead().path("status").asInt()).isEqualTo(201);
  }

  @Test
  void upstreamFailureRetainsSafeStatusAndSocketCloseDrainsQueuedMessages() {
    var stream = connection.open("http", "GET", "/", Map.of());
    connection.receive(
        new Frame(
            3,
            stream.id(),
            JSON.writeValueAsBytes(Map.of("code", 2, "reason", "private", "status", 503))));
    assertThatThrownBy(stream::awaitHead)
        .isInstanceOfSatisfying(
            StreamException.class,
            error -> {
              assertThat(error.status().value()).isEqualTo(503);
              assertThat(error.getMessage()).doesNotContain("private");
            });
    var socket = connection.open("ws", "GET", "/", Map.of());
    connection.receive(
        new Frame(1, socket.id(), JSON.writeValueAsBytes(Map.of("kind", "ws", "protocol", ""))));
    connection.receive(new Frame(2, socket.id(), new byte[] {1, 1, 'x'}));
    connection.receive(
        new Frame(3, socket.id(), JSON.writeValueAsBytes(Map.of("code", 4000, "reason", "exit"))));
    assertThat(socket.next()).containsExactly(1, 1, 'x');
    assertThatThrownBy(socket::next)
        .isInstanceOfSatisfying(
            StreamException.class, error -> assertThat(error.code()).isEqualTo(4000));
    assertThat(socket.socketReason()).isEqualTo("exit");
  }

  @Test
  void failedTransportSendReleasesEveryStream() {
    var failure =
        new StreamConnection(
            JSON,
            meters,
            new StreamProperties(3, Duration.ofSeconds(1), Duration.ofSeconds(1)),
            frame -> {
              throw new IllegalStateException();
            });
    assertThatThrownBy(() -> failure.open("http", "GET", "/", Map.of()))
        .isInstanceOf(StreamException.class);
    assertThat(failure.active()).isZero();
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "{\"kind\":\"http\",\"status\":201,\"status\":200,\"headers\":{}}",
        "{\"kind\":\"http\",\"status\":200,\"headers\":{}} {}",
        "\ufeff{\"kind\":\"http\",\"status\":200,\"headers\":{}}"
      })
  void rejectsAmbiguousOrNonCanonicalStreamJson(String head) {
    var stream = connection.open("http", "GET", "/", Map.of());
    connection.receive(new Frame(1, stream.id(), head.getBytes(StandardCharsets.UTF_8)));
    assertThatThrownBy(stream::awaitHead)
        .isInstanceOfSatisfying(
            StreamException.class, error -> assertThat(error.code()).isEqualTo(3));
    assertThat(connection.active()).isZero();
  }

  @Test
  void rejectsInvalidUtf8WithoutFailingAnotherStream() {
    var stream = connection.open("http", "GET", "/", Map.of());
    connection.receive(new Frame(1, stream.id(), new byte[] {(byte) 0xff}));
    assertThatThrownBy(stream::awaitHead)
        .isInstanceOfSatisfying(
            StreamException.class, error -> assertThat(error.code()).isEqualTo(3));
    assertThat(open().awaitHead().path("status").asInt()).isEqualTo(201);
  }
}
