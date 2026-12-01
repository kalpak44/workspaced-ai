package io.github.kalpak44.workspacedai.agenthub.control;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.springframework.http.HttpStatus;
import tools.jackson.databind.JsonNode;

final class SecretReplies {
  private record Pending(String expected, CompletableFuture<JsonNode> reply) {}

  private final Map<String, Pending> pending = new HashMap<>();

  synchronized CompletableFuture<JsonNode> register(String id, String type) {
    if (pending.size() >= 16) throw failed("too many pending secret operations");
    var reply = new CompletableFuture<JsonNode>();
    pending.put(
        id, new Pending(type.equals("secrets.list") ? "secrets.list.result" : "ack", reply));
    return reply;
  }

  synchronized void accept(EnvelopeCodec.Envelope envelope) {
    var request = pending.get(envelope.re());
    if (request == null) return;
    if (envelope.type().equals("error"))
      request.reply().completeExceptionally(failed("the VM refused the secret operation"));
    else if (envelope.type().equals(request.expected()))
      request.reply().complete(envelope.payload());
  }

  synchronized void remove(String id) {
    pending.remove(id);
  }

  synchronized void close() {
    pending
        .values()
        .forEach(
            p ->
                p.reply()
                    .completeExceptionally(
                        failed("the VM disconnected during the secret operation")));
    pending.clear();
  }

  static JsonNode await(CompletableFuture<JsonNode> reply) {
    try {
      return reply.get(Duration.ofSeconds(5).toMillis(), TimeUnit.MILLISECONDS);
    } catch (InterruptedException _) {
      Thread.currentThread().interrupt();
      throw failed("interrupted waiting for secret acknowledgement");
    } catch (ExecutionException | TimeoutException _) {
      throw failed("secret acknowledgement unavailable; retry the operation");
    }
  }

  private static MessageException failed(String message) {
    return new MessageException(HttpStatus.BAD_GATEWAY, message);
  }
}
