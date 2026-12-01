package io.github.kalpak44.workspacedai.agenthub.control;

import org.springframework.http.HttpStatusCode;

/** A bounded command failed before delivery; callers may retry using the request's business id. */
final class MessageException extends RuntimeException {
  private final HttpStatusCode status;

  MessageException(HttpStatusCode status, String message) {
    super(message);
    this.status = status;
  }

  HttpStatusCode status() {
    return status;
  }
}
