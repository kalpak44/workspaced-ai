package io.github.kalpak44.workspacedai.agenthub.streams;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties("workspaced.agent-hub.streams")
public record StreamProperties(
    @DefaultValue("128") int maxStreams,
    @DefaultValue("30s") Duration openTimeout,
    @DefaultValue("10m") Duration idleTimeout) {
  public StreamProperties {
    if (maxStreams < 1
        || maxStreams > 1024
        || openTimeout.isNegative()
        || openTimeout.isZero()
        || idleTimeout.isNegative()
        || idleTimeout.isZero()) {
      throw new IllegalArgumentException("invalid stream limits");
    }
  }
}
