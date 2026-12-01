package io.github.kalpak44.workspacedai.vmmanager.vm;

import static org.assertj.core.api.Assertions.assertThat;

import io.micrometer.core.instrument.MockClock;
import io.micrometer.core.instrument.simple.SimpleConfig;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import org.junit.jupiter.api.Test;

class StateConvergenceMetricsTest {
  @Test
  void exportsCumulativeBucketsAfterTheMicrometerSnapshotWindowExpires() {
    var clock = new MockClock();
    var registry = new SimpleMeterRegistry(SimpleConfig.DEFAULT, clock);
    var metrics = new StateConvergenceMetrics(registry);
    metrics.record(Duration.ofMillis(250));
    metrics.record(Duration.ofSeconds(120));
    clock.add(Duration.ofHours(1));
    assertThat(metrics.prometheus())
        .contains(
            "_bucket{le=\"0.1\"} 0\n",
            "_bucket{le=\"0.5\"} 1\n",
            "_bucket{le=\"300.0\"} 2\n",
            "_bucket{le=\"+Inf\"} 2\n",
            "_count 2\n",
            "_sum 120.25\n");
    assertThat(registry.get("workspaced.state.convergence").timer().count()).isEqualTo(2);
    registry.close();
  }
}
