package io.github.kalpak44.workspacedai.api.harness;

import java.io.IOException;
import java.io.OutputStream;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicBoolean;

final class OpenCodeHarnessTerminalListener implements WebSocket.Listener {

  final OutputStream output;

  final AtomicBoolean closed;

  final Runnable onExit;

  OpenCodeHarnessTerminalListener(OutputStream output, AtomicBoolean closed, Runnable onExit) {
    this.output = output;
    this.closed = closed;
    this.onExit = onExit;
  }

  @Override
  public void onOpen(WebSocket webSocket) {
    webSocket.request(1);
  }

  @Override
  public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
    write(data.toString().getBytes(StandardCharsets.UTF_8));
    webSocket.request(1);
    return null;
  }

  @Override
  public CompletionStage<?> onBinary(WebSocket webSocket, ByteBuffer data, boolean last) {
    var bytes = new byte[data.remaining()];
    data.get(bytes);
    if (bytes.length == 0 || bytes[0] != 0) {
      write(bytes);
    }
    webSocket.request(1);
    return null;
  }

  @Override
  public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
    exited();
    return null;
  }

  @Override
  public void onError(WebSocket webSocket, Throwable error) {
    exited();
  }

  void write(byte[] bytes) {
    try {
      synchronized (output) {
        output.write(bytes);
        output.flush();
      }
    } catch (IOException e) {
      throw new HarnessUnavailableException("could not relay terminal output", e);
    }
  }

  void exited() {
    if (closed.compareAndSet(false, true)) {
      onExit.run();
    }
  }
}
