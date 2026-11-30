package io.github.kalpak44.workspacedai.agenthub.tunnel;

import io.github.kalpak44.workspacedai.agenthub.agent.web.InternalRoutesFilter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

/**
 * Asks the other instances which of them holds a VM's idle worker, and carries a call through the
 * one that does. A carried call keeps the API's own headers, its caller token included, so the peer
 * authorizes it exactly as it would the API, and is marked {@link #FORWARDED} so the peer serves it
 * from its own workers rather than passing it on again.
 */
@Component
public class Peers {

  public static final String FORWARDED = "X-Agent-Hub-Forwarded";

  private static final Logger log = LoggerFactory.getLogger(Peers.class);

  // Hop-by-hop, or set by the JDK's client itself, which refuses to take them from a caller.
  private static final Set<String> NOT_FORWARDED =
      Set.of(
          "connection",
          "content-length",
          "date",
          "expect",
          "from",
          "host",
          "http2-settings",
          "keep-alive",
          "te",
          "trailer",
          "transfer-encoding",
          "upgrade",
          "via",
          "warning");

  private final PeerDirectory directory;
  private final PeerProperties properties;
  private final JsonMapper json;
  private final HttpClient http;

  public Peers(PeerDirectory directory, PeerProperties properties, JsonMapper json) {
    this.directory = directory;
    this.properties = properties;
    this.json = json;
    this.http =
        HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .followRedirects(HttpClient.Redirect.NEVER)
            .connectTimeout(properties.timeout())
            .build();
  }

  /** Whether a call was carried here by a peer, which then must not be passed on again. */
  static boolean forwarded(HttpServletRequest request) {
    return request.getHeader(FORWARDED) != null;
  }

  /** The first peer with an idle worker for the VM; a peer that cannot be asked is passed over. */
  Optional<URI> holding(UUID vmId, HttpServletRequest request) {
    var token = request.getHeader(InternalRoutesFilter.TOKEN_HEADER);
    for (var peer : directory.others()) {
      try {
        var answer =
            http.send(
                HttpRequest.newBuilder(URI.create(peer + "/internal/vms/" + vmId + "/workers"))
                    .timeout(properties.timeout())
                    .header(InternalRoutesFilter.TOKEN_HEADER, token == null ? "" : token)
                    .header(FORWARDED, "1")
                    .GET()
                    .build(),
                BodyHandlers.ofString());
        if (answer.statusCode() == 200 && json.readTree(answer.body()).path("idle").asInt(0) > 0) {
          return Optional.of(peer);
        }
      } catch (IOException | JacksonException e) {
        log.debug("could not ask peer {} for VM {}'s workers: {}", peer, vmId, e.getMessage());
      } catch (InterruptedException _) {
        Thread.currentThread().interrupt();
        return Optional.empty();
      }
    }
    return Optional.empty();
  }

  /**
   * Carries a plain HTTP call through the peer, streaming both bodies as they come.
   *
   * @return false when the peer had no worker after all and the call, having no body to have been
   *     spent, can be tried elsewhere; nothing has been answered then
   */
  boolean forward(URI peer, HttpServletRequest request, HttpServletResponse response) {
    var builder =
        HttpRequest.newBuilder(target(peer, "http", request))
            .method(request.getMethod(), body(request));
    headers(request)
        .forEach((name, values) -> values.forEach(value -> header(builder, name, value)));
    HttpResponse<InputStream> answer;
    try {
      answer = http.send(builder.header(FORWARDED, "1").build(), BodyHandlers.ofInputStream());
    } catch (IOException _) {
      throw TunnelException.dropped("the instance holding the harness connection is unreachable");
    } catch (InterruptedException _) {
      Thread.currentThread().interrupt();
      throw TunnelException.dropped("interrupted reaching the harness connection");
    }
    // Closed on every path, or the peer's connection stays held for as long as it streams.
    try (var body = answer.body()) {
      if (!hasBody(request) && noWorker(answer.statusCode(), answer.headers())) {
        return false;
      }
      response.setStatus(answer.statusCode());
      answer
          .headers()
          .map()
          .forEach(
              (name, values) -> {
                if (!ProxyHeaders.dropped(name)) {
                  values.forEach(value -> response.addHeader(name, value));
                }
              });
      // Flushed at once and after every read, so an event stream is never held back.
      response.flushBuffer();
      var out = response.getOutputStream();
      var buffer = new byte[HarnessProxyController.CHUNK];
      int read;
      while ((read = body.read(buffer)) >= 0) {
        out.write(buffer, 0, read);
        out.flush();
      }
    } catch (IOException e) {
      // The API has gone, or the peer has; closing the body tells the other.
      log.debug("Forwarded harness call ended early: {}", e.getMessage());
    }
    return true;
  }

  static boolean noWorker(int status, HttpHeaders headers) {
    return status == 503 && headers.firstValue(TunnelException.NO_WORKER).isPresent();
  }

  /**
   * Opens the API's socket through the peer; returns once the harness's end is open.
   *
   * @return empty when the peer had no worker after all, so the socket can be tried elsewhere
   */
  Optional<PeerSocketRelay> socket(URI peer, HttpServletRequest request) {
    var headers = headers(request);
    headers.keySet().removeIf(name -> name.toLowerCase(Locale.ROOT).startsWith("sec-websocket-"));
    headers.put(FORWARDED, List.of("1"));
    var protocols =
        Collections.list(request.getHeaders("Sec-WebSocket-Protocol")).stream()
            .flatMap(value -> Arrays.stream(value.split(",")))
            .map(String::strip)
            .filter(protocol -> !protocol.isEmpty())
            .toList();
    return PeerSocketRelay.open(
        http, target(peer, "ws", request), headers, protocols, properties.timeout());
  }

  // A value the JDK's client refuses, such as one it sets itself, is left out rather than failing
  // the whole call.
  static void header(HttpRequest.Builder builder, String name, String value) {
    try {
      builder.header(name, value);
    } catch (IllegalArgumentException _) {
      log.debug("left out header {}, which the client refuses", name);
    }
  }

  // The same raw path and query the API asked for, so the peer reads it exactly as this one did.
  private static URI target(URI peer, String scheme, HttpServletRequest request) {
    var query = request.getQueryString();
    return URI.create(
        scheme
            + "://"
            + peer.getRawAuthority()
            + request.getRequestURI()
            + (query == null ? "" : "?" + query));
  }

  private static Map<String, List<String>> headers(HttpServletRequest request) {
    var headers = new LinkedHashMap<String, List<String>>();
    for (var name : Collections.list(request.getHeaderNames())) {
      var lower = name.toLowerCase(Locale.ROOT);
      if (!NOT_FORWARDED.contains(lower) && !lower.startsWith("proxy-")) {
        headers.put(name, Collections.list(request.getHeaders(name)));
      }
    }
    return headers;
  }

  private static boolean hasBody(HttpServletRequest request) {
    return request.getContentLengthLong() > 0 || request.getHeader("Transfer-Encoding") != null;
  }

  // No body at all when the API sent none, so a GET is not turned into a chunked upload, and the
  // length kept when the API gave one, so the harness sees the same upload it would have.
  private static HttpRequest.BodyPublisher body(HttpServletRequest request) {
    if (!hasBody(request)) {
      return BodyPublishers.noBody();
    }
    var stream =
        BodyPublishers.ofInputStream(
            () -> {
              try {
                return request.getInputStream();
              } catch (IOException e) {
                throw new UncheckedIOException(e);
              }
            });
    var length = request.getContentLengthLong();
    return length > 0 ? BodyPublishers.fromPublisher(stream, length) : stream;
  }
}
