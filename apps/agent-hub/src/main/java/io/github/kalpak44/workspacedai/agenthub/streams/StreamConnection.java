package io.github.kalpak44.workspacedai.agenthub.streams;

import io.github.kalpak44.workspacedai.agenthub.control.FrameCodec.Frame;
import io.micrometer.core.instrument.MeterRegistry;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.function.Consumer;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** One bounded multiplexer per negotiated control connection. No downstream I/O on its reader. */
public final class StreamConnection {
  private final Map<Long, HarnessStream> streams = new HashMap<>();
  private final JsonMapper json;
  private final MeterRegistry meters;
  private final StreamProperties properties;
  private final StreamWriter writer;
  private long nextId = 2;
  private boolean closed;

  public StreamConnection(
      JsonMapper json, MeterRegistry meters, StreamProperties properties, Consumer<Frame> sender) {
    this.json =
        json.rebuild()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .build();
    this.meters = meters;
    this.properties = properties;
    this.writer = new StreamWriter(properties.maxStreams(), sender);
  }

  public HarnessStream open(String kind, String method, String path, Object headers) {
    if (!kind.equals("http") && !kind.equals("ws"))
      throw new IllegalArgumentException("invalid stream kind");
    byte[] payload =
        json.writeValueAsBytes(
            Map.of("kind", kind, "method", method, "path", path, "headers", headers));
    if (payload.length > 65536) throw new StreamException(3, 431);
    HarnessStream stream;
    synchronized (this) {
      if (closed) throw new StreamException(2, 503);
      if (streams.size() >= properties.maxStreams() || nextId > 0xfffffffeL)
        throw new StreamException(2, 503);
      stream = new HarnessStream(nextId, kind, this, properties);
      streams.put(nextId, stream);
      nextId += 2;
    }
    meters.counter("agent.hub.streams.open", "kind", kind).increment();
    send(new Frame(1, stream.id(), payload));
    return stream;
  }

  public void receive(Frame frame) {
    HarnessStream stream;
    synchronized (this) {
      stream = streams.get(frame.stream());
      if (stream == null
          && (frame.type() == 3 || frame.type() == 4)
          && frame.stream() % 2 == 0
          && frame.stream() < nextId) return;
    }
    if (stream == null) {
      closeFrame(frame.stream(), 3);
      return;
    }
    try {
      switch (frame.type()) {
        case 1 -> stream.opened(read(frame.payload()));
        case 2 -> stream.receive(frame.payload());
        case 3 -> stream.closed(read(frame.payload()));
        case 4 -> stream.credit(Integer.toUnsignedLong(ByteBuffer.wrap(frame.payload()).getInt()));
        default -> stream.abort(3);
      }
    } catch (RuntimeException _) {
      stream.abort(3);
    }
  }

  private JsonNode read(byte[] payload) {
    try {
      var text =
          StandardCharsets.UTF_8
              .newDecoder()
              .onMalformedInput(CodingErrorAction.REPORT)
              .onUnmappableCharacter(CodingErrorAction.REPORT)
              .decode(ByteBuffer.wrap(payload))
              .toString();
      if (text.startsWith("\ufeff")) throw new IllegalArgumentException("unexpected BOM");
      return json.readTree(text);
    } catch (CharacterCodingException e) {
      throw new IllegalArgumentException("invalid stream JSON", e);
    }
  }

  void send(Frame frame) {
    try {
      writer.send(frame);
    } catch (RuntimeException _) {
      disconnected();
      throw new StreamException(2, 502);
    }
  }

  /** Control envelopes share serialization and take priority over queued DATA. */
  public void control(Frame frame) {
    if (frame.type() != 0) throw new IllegalArgumentException("expected control frame");
    send(frame);
  }

  void closeFrame(long id, int code) {
    send(new Frame(3, id, json.writeValueAsBytes(Map.of("code", code, "reason", ""))));
  }

  void closeSocket(long id, int code, String reason) {
    send(new Frame(3, id, json.writeValueAsBytes(Map.of("code", code, "reason", reason))));
  }

  void finished(HarnessStream stream, int code, long sent, long received) {
    synchronized (this) {
      if (!streams.remove(stream.id(), stream)) return;
    }
    if (code != 0 && code < 1000)
      meters.counter("agent.hub.streams.errors", "code", Integer.toString(code)).increment();
    bytes(stream.kind(), "out", sent);
    bytes(stream.kind(), "in", received);
  }

  private void bytes(String kind, String direction, long bytes) {
    meters.summary("agent.hub.streams.bytes", "kind", kind, "direction", direction).record(bytes);
  }

  public void disconnected() {
    writer.close();
    Map<Long, HarnessStream> snapshot;
    synchronized (this) {
      closed = true;
      snapshot = Map.copyOf(streams);
    }
    snapshot.values().forEach(HarnessStream::disconnected);
  }

  public synchronized int active() {
    return streams.size();
  }
}
