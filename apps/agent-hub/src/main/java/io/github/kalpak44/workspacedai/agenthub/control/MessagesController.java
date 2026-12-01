package io.github.kalpak44.workspacedai.agenthub.control;

import io.github.kalpak44.workspacedai.agenthub.agent.web.InternalRoutesFilter;
import io.github.kalpak44.workspacedai.agenthub.tunnel.Peers;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
class MessagesController {
  private static final int MAX_BODY = 524288;
  private final ControlSocketHandler control;
  private final ConnectionStore connections;
  private final EnvelopeCodec codec;
  private final MessagePeers peers;
  private final MeterRegistry meters;

  MessagesController(
      ControlSocketHandler control,
      ConnectionStore connections,
      EnvelopeCodec codec,
      MessagePeers peers,
      MeterRegistry meters) {
    this.control = control;
    this.connections = connections;
    this.codec = codec;
    this.peers = peers;
    this.meters = meters;
  }

  @PostMapping(path = "/internal/vms/{vmId}/messages", consumes = "application/json")
  ResponseEntity<?> send(@PathVariable UUID vmId, HttpServletRequest request) throws IOException {
    var body = request.getInputStream().readNBytes(MAX_BODY + 1);
    if (body.length > MAX_BODY)
      throw new MessageException(HttpStatus.PAYLOAD_TOO_LARGE, "message is too large");
    var message = codec.message(body);
    if (message.type().startsWith("secrets.")) {
      if (control.hasLocalConnection(vmId)) return ResponseEntity.ok(control.secret(vmId, message));
      return forwardSecret(vmId, request, body);
    }
    switch (control.send(vmId, message)) {
      case SENT -> {
        count(message.type(), "sent");
        return ResponseEntity.accepted().build();
      }
      case CAPABILITY_REQUIRED ->
          throw new MessageException(
              HttpStatus.CONFLICT, "the connection did not negotiate the required capability");
      case UNAVAILABLE ->
          throw new MessageException(
              HttpStatus.BAD_GATEWAY, "the connection could not accept the message");
      case NO_CONNECTION -> {}
    }
    if (request.getHeader(Peers.FORWARDED) == null) {
      var owner = connections.owner(vmId).filter(o -> !control.local(o));
      if (owner.isPresent()) {
        int status =
            peers.forward(
                owner.get().pod(),
                vmId,
                body,
                request.getHeader(InternalRoutesFilter.TOKEN_HEADER));
        if (status == 202) {
          count(message.type(), "forwarded");
          return ResponseEntity.accepted().build();
        }
        if (status != 404)
          throw new MessageException(
              HttpStatusCode.valueOf(status), "the owning instance refused the message");
      }
    }
    count(message.type(), "no_connection");
    throw new MessageException(HttpStatus.NOT_FOUND, "the VM has no control connection");
  }

  private ResponseEntity<?> forwardSecret(UUID vmId, HttpServletRequest request, byte[] body) {
    if (request.getHeader(Peers.FORWARDED) == null) {
      var owner = connections.owner(vmId).filter(o -> !control.local(o));
      if (owner.isPresent())
        return peers.forwardSecret(
            owner.get().pod(), vmId, body, request.getHeader(InternalRoutesFilter.TOKEN_HEADER));
    }
    throw new MessageException(
        HttpStatus.CONFLICT, "start the workspace first; the VM is not connected");
  }

  private void count(String type, String outcome) {
    meters.counter("agent.hub.messages.sent", "type", type, "outcome", outcome).increment();
  }

  @ExceptionHandler(MessageException.class)
  ProblemDetail failed(MessageException e) {
    return ProblemDetail.forStatusAndDetail(e.status(), e.getMessage());
  }

  @ExceptionHandler(ProtocolException.class)
  ProblemDetail invalid(ProtocolException e) {
    return ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, "invalid message payload");
  }
}
