package io.github.kalpak44.workspacedai.agenthub.tunnel;

import io.github.kalpak44.workspacedai.agenthub.streams.HarnessStream;
import io.github.kalpak44.workspacedai.agenthub.streams.StreamException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.websocket.Session;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import org.springframework.web.socket.BinaryMessage;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.adapter.NativeWebSocketSession;

/** A stream consumer owns the downstream socket; a slow terminal never blocks control reads. */
final class StreamSocketRelay implements Relay {
  private static final int MAX_MESSAGE = 16 * 1024 * 1024;
  private final HarnessStream stream;
  private final List<String> protocols;
  private final ByteArrayOutputStream outgoing = new ByteArrayOutputStream();
  private int outgoingOpcode;

  StreamSocketRelay(HarnessStream stream, HttpServletRequest request) {
    this.stream = stream;
    protocols =
        Collections.list(request.getHeaders("Sec-WebSocket-Protocol")).stream()
            .flatMap(value -> Arrays.stream(value.split(",")))
            .map(String::strip)
            .toList();
  }

  String awaitOpen() {
    try {
      var protocol = stream.awaitHead().path("protocol").asString();
      if (!protocol.isEmpty() && !protocols.contains(protocol)) {
        stream.abort(3);
        throw TunnelException.dropped("the harness selected an unoffered subprotocol");
      }
      return protocol;
    } catch (RuntimeException e) {
      stream.close();
      throw e;
    }
  }

  @Override
  public void bind(WebSocketSession session) {
    if (session instanceof NativeWebSocketSession nativeSession
        && nativeSession.getNativeSession(Session.class) instanceof Session standard) {
      standard.getUserProperties().put("org.apache.tomcat.websocket.BLOCKING_SEND_TIMEOUT", 30000L);
    }
    Thread.ofVirtual().name("harness-stream-socket").start(() -> receive(session));
  }

  private void receive(WebSocketSession session) {
    var message = new ByteArrayOutputStream();
    int opcode = 0;
    try {
      byte[] fragment;
      while ((fragment = stream.next()) != null) {
        int nextOpcode = fragment.length < 2 ? 0 : fragment[0] & 0xff;
        if (!validFragment(fragment, opcode, message.size())) {
          stream.abort(3);
          break;
        }
        opcode = nextOpcode;
        message.write(fragment, 2, fragment.length - 2);
        if ((fragment[1] & 1) != 0) {
          deliver(session, opcode, message.toByteArray());
          message.reset();
          opcode = 0;
        }
        stream.consumed(fragment.length);
      }
      shut(session, CloseStatus.PROTOCOL_ERROR);
    } catch (StreamException e) {
      shut(session, closeStatus(e));
    } catch (CharacterCodingException _) {
      stream.abort(3);
      shut(session, CloseStatus.BAD_DATA);
    } catch (IOException _) {
      stream.abort(1);
      shut(session, CloseStatus.SERVER_ERROR);
    } finally {
      stream.close();
    }
  }

  private CloseStatus closeStatus(StreamException error) {
    if (HarnessStream.socketCode(error.code()))
      return new CloseStatus(error.code(), stream.socketReason());
    return error.code() == 3 ? CloseStatus.PROTOCOL_ERROR : CloseStatus.SERVER_ERROR;
  }

  private static boolean validFragment(byte[] fragment, int opcode, int size) {
    if (fragment.length < 2) return false;
    int nextOpcode = fragment[0] & 0xff;
    return (nextOpcode == 1 || nextOpcode == 2)
        && (fragment[1] & 0xfe) == 0
        && (opcode == 0 || opcode == nextOpcode)
        && size + fragment.length - 2 <= MAX_MESSAGE;
  }

  private static void deliver(WebSocketSession session, int opcode, byte[] bytes)
      throws IOException {
    if (opcode == 2) session.sendMessage(new BinaryMessage(bytes));
    else {
      var text =
          StandardCharsets.UTF_8
              .newDecoder()
              .onMalformedInput(CodingErrorAction.REPORT)
              .onUnmappableCharacter(CodingErrorAction.REPORT)
              .decode(ByteBuffer.wrap(bytes))
              .toString();
      session.sendMessage(new TextMessage(text));
    }
  }

  private static void shut(WebSocketSession session, CloseStatus status) {
    try {
      session.close(status);
    } catch (IOException _) {
      // The caller has already gone.
    }
  }

  @Override
  public void abandon() {
    stream.close();
  }

  @Override
  public void fromApi(TextMessage part) {
    fromApi(1, part.getPayload().getBytes(StandardCharsets.UTF_8), part.isLast());
  }

  @Override
  public void fromApi(BinaryMessage part) {
    var bytes = new byte[part.getPayloadLength()];
    part.getPayload().get(bytes);
    fromApi(2, bytes, part.isLast());
  }

  private void fromApi(int opcode, byte[] bytes, boolean last) {
    if (outgoingOpcode != 0 && outgoingOpcode != opcode
        || outgoing.size() + bytes.length > MAX_MESSAGE) {
      stream.abort(3);
      outgoing.reset();
      return;
    }
    outgoingOpcode = opcode;
    outgoing.writeBytes(bytes);
    if (!last) return;
    var message = outgoing.toByteArray();
    outgoing.reset();
    outgoingOpcode = 0;
    try {
      int offset = 0;
      do {
        int length = Math.min(HarnessStream.CHUNK - 2, message.length - offset);
        var fragment = new byte[length + 2];
        fragment[0] = (byte) opcode;
        fragment[1] = (byte) (offset + length == message.length ? 1 : 0);
        System.arraycopy(message, offset, fragment, 2, length);
        stream.send(fragment);
        offset += length;
      } while (offset < message.length);
    } catch (StreamException _) {
      stream.close();
    }
  }

  @Override
  public void apiClosed(CloseStatus status) {
    // Do not forward arbitrary client close reasons; they may contain request contents.
    int code = HarnessStream.socketCode(status.getCode()) ? status.getCode() : 1000;
    stream.closeSocket(code, "");
  }
}
