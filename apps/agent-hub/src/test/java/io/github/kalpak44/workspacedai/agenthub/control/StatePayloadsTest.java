package io.github.kalpak44.workspacedai.agenthub.control;

import static org.assertj.core.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

class StatePayloadsTest {
  final EnvelopeCodec codec = new EnvelopeCodec();
  final JsonMapper json = JsonMapper.builder().build();

  @Test
  void validatesAppliedRevisionResultAndBoundedDetail() {
    for (var payload :
        List.of(
            Map.of("revision", 0, "result", "ok"),
            Map.of("revision", 1.0, "result", "ok"),
            Map.of("revision", 1, "result", "bad"),
            Map.of("revision", 1, "result", "ok", "detail", "é".repeat(513)))) {
      assertThatThrownBy(() -> codec.encode("state.applied", null, payload, Instant.now()))
          .isInstanceOf(ProtocolException.class);
    }
    codec.encode(
        "state.applied",
        null,
        Map.of("revision", 1, "result", "failed", "detail", "é".repeat(512)),
        Instant.now());
  }

  @Test
  void validatesCompleteSnapshotsBeforeBackendDelivery() {
    String valid =
        """
        {"type":"state.desired","payload":{"revision":1,"harness":{"image":"image","environment":{"ZONE":"UTC"},"restartGeneration":0},"firewall":{"rules":[]},"tasks":{"enabled":true}}}
        """;
    assertThat(codec.message(valid.getBytes(StandardCharsets.UTF_8)).type())
        .isEqualTo("state.desired");
    for (String invalid :
        List.of(
            valid.replace("\"revision\":1", "\"revision\":0"),
            valid.replace("\"restartGeneration\":0", "\"restartGeneration\":-1"),
            valid.replace("\"image\":\"image\"", "\"image\":\"\""),
            valid.replace("\"ZONE\"", "\"BAD-NAME\""),
            valid.replace("\"UTC\"", "5"),
            valid.replace("\"rules\":[]", "\"rules\":[{}]"),
            valid.replace("\"enabled\":true", "\"enabled\":null"))) {
      assertThatThrownBy(() -> codec.message(invalid.getBytes(StandardCharsets.UTF_8)))
          .isInstanceOf(ProtocolException.class);
    }
  }
}
