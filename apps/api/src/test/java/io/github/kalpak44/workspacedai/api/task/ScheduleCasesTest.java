package io.github.kalpak44.workspacedai.api.task;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

class ScheduleCasesTest {
  @Test
  void sharedCronContract() throws Exception {
    var path = Path.of(System.getProperty("basedir"), "../harness/fixtures/cron-cases.json");
    var cases = JsonMapper.builder().build().readTree(path.toFile());
    var failures = new StringBuilder();
    for (var c : cases) {
      var schedule = Schedule.of(c.path("cron").asString(), c.path("timezone").asString());
      var after = Instant.parse(c.path("after").asString());
      var actual = schedule.flatMap(s -> s.next(after));
      var result = actual.map(Instant::toString).orElse("rejected");
      var expected = c.path("valid").asBoolean(true) ? c.path("next").asString() : "rejected";
      if (c.path("valid").asBoolean(true)) {
        var expectedInstant = Instant.parse(expected);
        assertThat(schedule.orElseThrow().matches(expectedInstant))
            .as(c.path("name").asString())
            .isTrue();
        assertThat(schedule.orElseThrow().matches(expectedInstant.plusSeconds(1))).isFalse();
        if (c.path("name").asString().contains("fall-once"))
          assertThat(schedule.orElseThrow().matches(after.plusSeconds(3600))).isFalse();
      }
      if (!result.equals(expected))
        failures.append(c.path("name").asString() + ": " + result + " != " + expected + "\n");
    }
    assertThat(failures.toString()).isEmpty();
  }
}
