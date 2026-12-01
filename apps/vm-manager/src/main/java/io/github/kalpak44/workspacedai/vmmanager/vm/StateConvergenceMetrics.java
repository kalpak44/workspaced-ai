package io.github.kalpak44.workspacedai.vmmanager.vm;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.time.Duration;
import java.util.List;
import org.springframework.stereotype.Component;

/** Fixed histogram boundaries keep metric storage bounded and support fleet p50/p99 queries. */
@Component
class StateConvergenceMetrics {
  private static final List<Double> BOUNDARIES =
      List.of(0.1, 0.5, 1.0, 2.0, 5.0, 10.0, 30.0, 60.0, 90.0, 300.0);
  private final Timer convergence;
  private final long[] counts = new long[BOUNDARIES.size()];
  private long count;
  private double totalSeconds;

  StateConvergenceMetrics(MeterRegistry registry) {
    convergence =
        Timer.builder("workspaced.state.convergence")
            .serviceLevelObjectives(
                Duration.ofMillis(100),
                Duration.ofMillis(500),
                Duration.ofSeconds(1),
                Duration.ofSeconds(2),
                Duration.ofSeconds(5),
                Duration.ofSeconds(10),
                Duration.ofSeconds(30),
                Duration.ofSeconds(60),
                Duration.ofSeconds(90),
                Duration.ofMinutes(5))
            .register(registry);
  }

  synchronized void record(Duration duration) {
    convergence.record(duration);
    var seconds = duration.toNanos() / 1e9;
    count++;
    totalSeconds += seconds;
    for (int i = 0; i < counts.length; i++) {
      if (seconds <= BOUNDARIES.get(i)) counts[i]++;
    }
  }

  synchronized String prometheus() {
    var name = "workspaced_state_convergence_seconds";
    var output = new StringBuilder("# TYPE " + name + " histogram\n");
    // Micrometer's snapshot buckets expire; this text endpoint needs cumulative Prometheus buckets.
    for (int i = 0; i < counts.length; i++) {
      output
          .append(name)
          .append("_bucket{le=\"")
          .append(BOUNDARIES.get(i))
          .append("\"} ")
          .append(counts[i])
          .append('\n');
    }
    return output
        .append(name)
        .append("_bucket{le=\"+Inf\"} ")
        .append(count)
        .append('\n')
        .append(name)
        .append("_count ")
        .append(count)
        .append('\n')
        .append(name)
        .append("_sum ")
        .append(totalSeconds)
        .append('\n')
        .toString();
  }
}
