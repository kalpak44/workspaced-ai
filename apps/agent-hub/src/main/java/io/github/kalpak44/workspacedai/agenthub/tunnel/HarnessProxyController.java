package io.github.kalpak44.workspacedai.agenthub.tunnel;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.time.Duration;
import java.util.Arrays;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.socket.CloseStatus;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The API's plain HTTP calls to a VM's harness, each carried by one of the VM's tunnel workers.
 * Socket upgrades on the same paths go to {@link HarnessSocketHandler} instead. Like every internal
 * route, {@code InternalRoutesFilter} refuses it through the ingress.
 *
 * <p>The request thread blocks for the whole exchange, which is cheap on a virtual thread and is
 * what keeps an event stream open as long as it runs: there is no async request to time out.
 */
@RestController
public class HarnessProxyController {

  static final Logger log = LoggerFactory.getLogger(HarnessProxyController.class);

  // Under the 32 KiB a WebSocket library reads per message by default.
  static final int CHUNK = 16 * 1024;
  // A harness that never answers would otherwise hold its worker for good.
  static final Duration ANSWER_TIMEOUT = Duration.ofMinutes(10);

  private final WorkerRouter router;
  private final Peers peers;
  private final JsonMapper json;
  private final StreamRouter streams;

  public HarnessProxyController(
      WorkerRouter router, Peers peers, JsonMapper json, StreamRouter streams) {
    this.router = router;
    this.peers = peers;
    this.json = json;
    this.streams = streams;
  }

  @RequestMapping(
      path = "/internal/vms/{vmId}/harness/**",
      method = {
        RequestMethod.GET,
        RequestMethod.HEAD,
        RequestMethod.POST,
        RequestMethod.PUT,
        RequestMethod.PATCH,
        RequestMethod.DELETE,
        RequestMethod.OPTIONS,
        RequestMethod.TRACE
      })
  public void proxy(
      @PathVariable String vmId, HttpServletRequest request, HttpServletResponse response) {
    var target = HarnessTarget.of(request, vmId);
    var route = streams.route(target.vmId(), request);
    if (route.isPresent()) {
      var selected = route.get();
      if (selected.local() != null)
        StreamHttpProxy.carry(selected.local(), target, request, response);
      else if (!peers.forward(selected.peer(), request, response))
        throw TunnelException.notConnected();
      return;
    }
    var head =
        json.createObjectNode()
            .put("type", "http")
            .put("method", request.getMethod())
            .put("path", target.path());
    head.set("headers", json.valueToTree(ProxyHeaders.ofRequest(request)));
    var exchange = new HarnessProxyControllerExchange();
    router.carry(
        target.vmId(),
        exchange,
        head,
        request,
        worker -> {
          try {
            send(request, worker);
            answer(exchange, response);
          } finally {
            exchange.finish();
            worker.close(CloseStatus.NORMAL);
          }
          return true;
        },
        peer -> peers.forward(peer, request, response) ? Optional.of(true) : Optional.empty());
  }

  private void send(HttpServletRequest request, Worker worker) {
    try (var body = request.getInputStream()) {
      var buffer = new byte[CHUNK];
      int read;
      while ((read = body.read(buffer)) >= 0) {
        if (read > 0) {
          worker.send(Arrays.copyOf(buffer, read));
        }
      }
      worker.send(json.createObjectNode().put("type", "end"));
    } catch (IOException _) {
      throw TunnelException.dropped("the request could not be passed to the harness");
    }
  }

  private void answer(HarnessProxyControllerExchange exchange, HttpServletResponse response) {
    var message =
        switch (exchange.next(ANSWER_TIMEOUT)) {
          case JsonNode head when "response".equals(type(head)) -> head;
          case JsonNode error when "error".equals(type(error)) -> throw TunnelException.of(error);
          case null ->
              throw exchange.socketClosed
                  ? TunnelException.dropped("the harness connection closed before it answered")
                  : new TunnelException(HttpStatus.GATEWAY_TIMEOUT, "the harness did not answer");
          default -> throw TunnelException.dropped("the harness answered out of turn");
        };
    response.setStatus(message.path("status").asInt(502));
    for (var header : message.path("headers").properties()) {
      if (ProxyHeaders.dropped(header.getKey())) {
        continue;
      }
      for (var value : header.getValue()) {
        response.addHeader(header.getKey(), value.asString());
      }
    }
    try {
      // Flushed at once and after every frame, so an event stream is never held back.
      response.flushBuffer();
      var out = response.getOutputStream();
      while (exchange.next(null) instanceof byte[] chunk) {
        out.write(chunk);
        out.flush();
      }
    } catch (IOException e) {
      // The API has gone; closing the worker tells the harness.
      log.debug("Harness call abandoned by its caller: {}", e.getMessage());
    }
  }

  static String type(JsonNode message) {
    return message.path("type").asString("");
  }
}
