package io.github.kalpak44.workspacedai.agenthub.control;

import io.github.kalpak44.workspacedai.agenthub.agent.web.InternalRoutesFilter;
import io.github.kalpak44.workspacedai.agenthub.tunnel.PeerProperties;
import io.github.kalpak44.workspacedai.agenthub.tunnel.Peers;
import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse.BodyHandlers;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/** Direct registry routing, retaining the tunnel's caller token and one-hop loop guard. */
@Component
class MessagePeers {
  private final PeerProperties properties;
  private final HttpClient http;

  MessagePeers(PeerProperties properties) {
    this.properties = properties;
    this.http =
        HttpClient.newBuilder()
            .connectTimeout(properties.timeout())
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();
  }

  int forward(String pod, UUID vmId, byte[] body, String token) {
    try {
      var target =
          new URI(
              "http",
              null,
              pod,
              properties.port(),
              "/api/v1/internal/vms/" + vmId + "/messages",
              null,
              null);
      return http.send(
              HttpRequest.newBuilder(target)
                  .timeout(properties.timeout())
                  .header(InternalRoutesFilter.TOKEN_HEADER, token)
                  .header(Peers.FORWARDED, "1")
                  .header("Content-Type", "application/json")
                  .POST(BodyPublishers.ofByteArray(body))
                  .build(),
              BodyHandlers.discarding())
          .statusCode();
    } catch (IOException | URISyntaxException | IllegalArgumentException _) {
      throw new MessageException(
          HttpStatus.BAD_GATEWAY, "the instance holding the connection is unreachable");
    } catch (InterruptedException _) {
      Thread.currentThread().interrupt();
      throw new MessageException(HttpStatus.BAD_GATEWAY, "interrupted reaching the connection");
    }
  }
}
