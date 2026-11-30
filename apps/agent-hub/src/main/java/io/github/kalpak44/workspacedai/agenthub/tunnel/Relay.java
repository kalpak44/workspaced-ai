package io.github.kalpak44.workspacedai.agenthub.tunnel;

import org.springframework.web.socket.BinaryMessage;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;

/** One of the API's sockets relayed onward, through a worker here or through a peer instance. */
interface Relay {

  /** The API's socket is established. */
  void bind(WebSocketSession session);

  /** Abandons the exchange before the API's socket exists. */
  void abandon();

  void fromApi(TextMessage part);

  void fromApi(BinaryMessage part);

  void apiClosed(CloseStatus status);
}
