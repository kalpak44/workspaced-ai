package io.github.kalpak44.workspacedai.agenthub;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

class AgentHubPropertiesTest {

  @Test
  void defaultsToOneMinuteAndBindsATouchIntervalOverride() {
    assertThat(properties(Map.of("vm-manager-url", "http://vm-manager")).touchInterval())
        .isEqualTo(Duration.ofMinutes(1));
    assertThat(properties(Map.of("touch-interval", "PT5S")).touchInterval())
        .isEqualTo(Duration.ofSeconds(5));
  }

  private AgentHubProperties properties(Map<String, String> values) {
    var source = new MapConfigurationPropertySource();
    values.forEach((key, value) -> source.put("workspaced.agent-hub." + key, value));
    return new Binder(source)
        .bind("workspaced.agent-hub", Bindable.of(AgentHubProperties.class))
        .get();
  }
}
