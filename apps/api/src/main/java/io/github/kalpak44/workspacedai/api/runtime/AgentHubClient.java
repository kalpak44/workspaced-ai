package io.github.kalpak44.workspacedai.api.runtime;

import static io.github.kalpak44.workspacedai.api.util.UrlPaths.withoutTrailingSlashes;

import io.github.kalpak44.workspacedai.api.harness.Harness;
import io.github.kalpak44.workspacedai.api.harness.HarnessUnavailableException;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Component;

/** Internal hub commands use the same rotating service-account token as harness tunnel calls. */
@Component
public class AgentHubClient {
  private final AgentHubProperties properties;
  private final Harness transport;

  public AgentHubClient(AgentHubProperties properties, Harness transport) {
    this.properties = properties;
    this.transport = transport;
  }

  public void firewallResult(UUID vmId, String requestId, String text) {
    if (text.getBytes(StandardCharsets.UTF_8).length > 65_536) {
      throw new HarnessUnavailableException("firewall result exceeds its limit");
    }
    if (!properties.isConfigured())
      throw new HarnessUnavailableException("agent hub is not configured");
    var target =
        URI.create(
            withoutTrailingSlashes(properties.url().toString())
                + "/internal/vms/"
                + vmId
                + "/messages");
    transport.sendHubMessage(
        target,
        properties.tokenFile(),
        Map.of("type", "firewall.result", "payload", Map.of("requestId", requestId, "text", text)));
  }

  public static Optional<String> callerToken(Path file) {
    if (file == null) return Optional.empty();
    try {
      return Optional.of(Files.readString(file).strip()).filter(token -> !token.isEmpty());
    } catch (IOException _) {
      return Optional.empty();
    }
  }
}
