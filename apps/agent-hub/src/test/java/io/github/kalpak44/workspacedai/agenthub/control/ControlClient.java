package io.github.kalpak44.workspacedai.agenthub.control;

import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import tools.jackson.databind.JsonNode;

final class ControlClient implements WebSocket.Listener, AutoCloseable {
  record Closed(int code) {}

  private final BlockingQueue<Object> received = new LinkedBlockingQueue<>();
  private final ByteArrayOutputStream binary = new ByteArrayOutputStream();
  WebSocket socket;

  static CompletableFuture<ControlClient> open(
      URI uri, Map<String, String> headers, String... protocols) {
    var client = new ControlClient();
    var builder = HttpClient.newHttpClient().newWebSocketBuilder();
    headers.forEach(builder::header);
    if (protocols.length > 0)
      builder.subprotocols(protocols[0], Arrays.copyOfRange(protocols, 1, protocols.length));
    return builder
        .buildAsync(uri, client)
        .thenApply(
            ws -> {
              client.socket = ws;
              return client;
            });
  }

  Object next() throws Exception {
    var value = received.poll(5, TimeUnit.SECONDS);
    if (value == null) throw new AssertionError("No control message within 5 seconds");
    return value;
  }

  JsonNode envelope() throws Exception {
    var frame = FrameCodec.decode(ByteBuffer.wrap((byte[]) next()));
    return ProtocolVectors.JSON.readTree(frame.payload());
  }

  void send(ByteBuffer frame) {
    socket.sendBinary(frame, true).join();
  }

  @Override
  public CompletionStage<?> onBinary(WebSocket ws, ByteBuffer data, boolean last) {
    byte[] part = new byte[data.remaining()];
    data.get(part);
    binary.writeBytes(part);
    if (last) {
      received.add(binary.toByteArray());
      binary.reset();
    }
    ws.request(1);
    return null;
  }

  @Override
  public CompletionStage<?> onPong(WebSocket ws, ByteBuffer data) {
    byte[] bytes = new byte[data.remaining()];
    data.get(bytes);
    received.add(ByteBuffer.wrap(bytes));
    ws.request(1);
    return null;
  }

  @Override
  public CompletionStage<?> onClose(WebSocket ws, int status, String reason) {
    received.add(new Closed(status));
    return null;
  }

  @Override
  public void onError(WebSocket ws, Throwable error) {
    received.add(error);
  }

  @Override
  public void close() {
    if (!socket.isOutputClosed()) socket.sendClose(1000, "").exceptionally(_ -> null).join();
  }
}
