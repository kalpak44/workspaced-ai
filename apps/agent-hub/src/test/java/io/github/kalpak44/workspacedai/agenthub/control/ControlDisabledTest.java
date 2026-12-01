package io.github.kalpak44.workspacedai.agenthub.control;

import static org.assertj.core.api.Assertions.*;

import io.github.kalpak44.workspacedai.agenthub.TestCallers;
import io.github.kalpak44.workspacedai.agenthub.TestDatabase;
import io.github.kalpak44.workspacedai.agenthub.agent.EnrollmentService;
import java.net.URI;
import java.nio.ByteBuffer;
import java.util.HexFormat;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;

/** No feature override: the shipped default must still permit negotiation and legacy fallback. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({TestDatabase.class, TestCallers.class, ControlRoutesTest.FixedTime.class})
class ControlDisabledTest {
  @LocalServerPort int port;
  @Autowired EnrollmentService enrollments;
  @Autowired FeatureProperties features;

  @Test
  void disabledByDefaultNegotiatesEmptyFeaturesThenCloses() throws Exception {
    assertThat(features.tasksV1()).isFalse();
    var handshake = ProtocolVectors.ALL.path("handshake");
    var vm = UUID.randomUUID();
    enrollments.enroll(
        vm, enrollments.issue(vm).token(), handshake.path("publicKeyBase64").asText());
    var canonical = handshake.path("canonical").asText();
    var headers =
        Map.of(
            "X-Agent-Vm",
            vm.toString(),
            "X-Agent-Timestamp",
            handshake.path("timestamp").asText(),
            "X-Agent-Signature-V2",
            handshake.path("nonce").asText() + ":" + ControlRoutesTest.sign(canonical));
    try (var client =
        ControlClient.open(URI.create("ws://localhost:" + port + "/api/v1/agent/connect"), headers)
            .get(5, TimeUnit.SECONDS)) {
      client.send(
          ByteBuffer.wrap(
              HexFormat.of()
                  .parseHex(ProtocolVectors.ALL.path("frames").get(0).path("hex").asText())));
      var welcome = client.envelope();
      assertThat(welcome.path("type").asText()).isEqualTo("welcome");
      assertThat(welcome.path("payload").path("features").isArray()).isTrue();
      assertThat(welcome.path("payload").path("features").size()).isZero();
      assertThat(client.next()).isEqualTo(new ControlClient.Closed(1000));
    }
  }
}
