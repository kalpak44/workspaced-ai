package io.github.kalpak44.workspacedai.agenthub.streams;

import io.github.kalpak44.workspacedai.agenthub.tunnel.TunnelException;
import org.springframework.http.HttpStatusCode;

/** A bounded, public error: peer reasons may contain untrusted request contents. */
public final class StreamException extends TunnelException {
  private final int code;

  StreamException(int code, int status) {
    super(HttpStatusCode.valueOf(status), message(code));
    this.code = code;
  }

  public int code() {
    return code;
  }

  private static String message(int code) {
    return switch (code) {
      case 1 -> "the harness stream was cancelled";
      case 4 -> "the harness stream timed out";
      case 5 -> "the harness stream exceeded its flow-control limit";
      default -> "the harness stream failed";
    };
  }
}
