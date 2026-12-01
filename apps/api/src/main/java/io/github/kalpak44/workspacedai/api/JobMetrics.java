package io.github.kalpak44.workspacedai.api;

import io.micrometer.core.instrument.DistributionSummary;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.stereotype.Component;

/** Counts inspected records, including failed visits, without tagging their identities. */
@Component
public class JobMetrics {
  private final MeterRegistry registry;

  public JobMetrics(MeterRegistry registry) {
    this.registry = registry;
  }

  public Pass start(String job) {
    return new Pass(
        Timer.start(registry),
        Timer.builder("control.plane.job.duration").tag("job", job).register(registry),
        DistributionSummary.builder("control.plane.job.visited")
            .tag("job", job)
            .register(registry));
  }

  public static final class Pass implements AutoCloseable {
    private final Timer.Sample sample;
    private final Timer duration;
    private final DistributionSummary visits;
    private final AtomicInteger visited = new AtomicInteger();

    private Pass(Timer.Sample sample, Timer duration, DistributionSummary visits) {
      this.sample = sample;
      this.duration = duration;
      this.visits = visits;
    }

    public void visit() {
      visited.incrementAndGet();
    }

    @Override
    public void close() {
      visits.record(visited.get());
      sample.stop(duration);
    }
  }
}
