package io.github.kalpak44.workspacedai.api.terminal;

import java.io.IOException;
import java.io.OutputStream;
import java.util.Arrays;
import org.springframework.web.socket.BinaryMessage;
import org.springframework.web.socket.WebSocketSession;

final class TerminalWebSocketHandlerSocketOutput extends OutputStream {

  final WebSocketSession session;

  TerminalWebSocketHandlerSocketOutput(WebSocketSession session) {
    this.session = session;
  }

  @Override
  public synchronized void write(int value) throws IOException {
    write(new byte[] {(byte) value});
  }

  @Override
  public synchronized void write(byte[] bytes, int offset, int length) throws IOException {
    if (session.isOpen()) {
      session.sendMessage(new BinaryMessage(Arrays.copyOfRange(bytes, offset, offset + length)));
    }
  }
}
