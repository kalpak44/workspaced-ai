package io.github.kalpak44.workspacedai.agenthub.control;

import static org.assertj.core.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

class EnvelopeCodecTest {
  private final EnvelopeCodec codec = new EnvelopeCodec();

  @Test
  void taskEventsValidateNamesMinutesUtf8SizeHashAndCorrelation() throws Exception {
    var prompt = "é".repeat(32768);
    var payload = new HashMap<String, Object>();
    payload.put("task", "daily_01");
    payload.put("minute", "2026-12-01T09:00:00Z");
    payload.put("prompt", prompt);
    payload.put(
        "sha256",
        HexFormat.of()
            .formatHex(
                MessageDigest.getInstance("SHA-256")
                    .digest(prompt.getBytes(StandardCharsets.UTF_8))));
    codec.encode("event.task.due", null, payload, Instant.now());
    assertThatThrownBy(
            () ->
                codec.encode(
                    "event.task.due", "01KBDYKGM00000000000000001", payload, Instant.now()))
        .isInstanceOf(ProtocolException.class);
    for (var entry :
        Map.of(
                "task", List.of("", "../daily", "a".repeat(64), "daily.md"),
                "minute",
                    List.of(
                        "2026-12-01T09:00:01Z",
                        "2026-12-01T09:00:00.001Z",
                        "2026-12-01T09:00:00+00:00",
                        "2026-13-01T09:00:00Z",
                        "2026-12-01T24:00:00Z"),
                "prompt", List.of(prompt + "é", 42),
                "sha256", List.of("0".repeat(64), "A".repeat(64), "bad", 42))
            .entrySet()) {
      for (var value : entry.getValue()) {
        var invalid = new HashMap<>(payload);
        invalid.put(entry.getKey(), value);
        assertThatThrownBy(() -> codec.encode("event.task.due", null, invalid, Instant.now()))
            .as(entry.getKey())
            .isInstanceOf(ProtocolException.class);
      }
    }
    for (var field : List.of("task", "minute", "prompt", "sha256")) {
      var invalid = new HashMap<>(payload);
      invalid.remove(field);
      assertThatThrownBy(() -> codec.encode("event.task.due", null, invalid, Instant.now()))
          .isInstanceOf(ProtocolException.class);
    }
  }

  @Test
  void secretPayloadsEnforceNamesUtf8LimitsAndSortedUniqueHashes() {
    var id = "01KBDYKGM00000000000000001";
    codec.encode(
        "secrets.put", null, Map.of("name", "TOKEN", "value", "é".repeat(32768)), Instant.now());
    codec.encode("secrets.put", null, Map.of("name", "TOKEN", "value", ""), Instant.now());
    codec.encode("secrets.delete", null, Map.of("name", "TOKEN"), Instant.now());
    codec.encode("secrets.list", null, Map.of(), Instant.now());
    for (var name :
        List.of(
            "",
            "1TOKEN",
            "a".repeat(101),
            "USER_TIMEZONE",
            "OPENCODE_TEST",
            "OPENAI_API_KEY",
            "DEEPSEEK_BASE_URL")) {
      assertThatThrownBy(
              () ->
                  codec.encode(
                      "secrets.put", null, Map.of("name", name, "value", "x"), Instant.now()))
          .isInstanceOf(ProtocolException.class);
    }
    for (var value : List.of("é".repeat(32769), "a\0b")) {
      assertThatThrownBy(
              () ->
                  codec.encode(
                      "secrets.put", null, Map.of("name", "TOKEN", "value", value), Instant.now()))
          .isInstanceOf(ProtocolException.class);
    }
    var one = Map.of("name", "ALPHA", "sha256", "a".repeat(64));
    var two = Map.of("name", "TOKEN", "sha256", "b".repeat(64));
    codec.encode("secrets.list.result", id, Map.of("names", List.of(one, two)), Instant.now());
    for (var names :
        List.of(
            List.of(two, one),
            List.of(one, one),
            List.of(Map.of("name", "TOKEN", "sha256", "A".repeat(64))),
            List.of(Map.of("name", "OPENCODE_PASSWORD", "sha256", "a".repeat(64))))) {
      assertThatThrownBy(
              () -> codec.encode("secrets.list.result", id, Map.of("names", names), Instant.now()))
          .isInstanceOf(ProtocolException.class);
    }
    assertThatThrownBy(
            () ->
                codec.encode(
                    "secrets.list.result", null, Map.of("names", List.of(one)), Instant.now()))
        .isInstanceOf(ProtocolException.class);
    assertThatThrownBy(() -> codec.encode("secrets.list", id, Map.of(), Instant.now()))
        .isInstanceOf(ProtocolException.class);
    assertThatThrownBy(
            () -> codec.encode("secrets.list", null, Map.of("unexpected", true), Instant.now()))
        .isInstanceOf(ProtocolException.class);
  }

  @Test
  void eventPayloadsEnforceTypesGrammarsUtf8BoundsAndUnsolicitedCorrelation() {
    String id = "01KBDYKGM00000000000000001";
    for (var entry :
        Map.of(
                "event.firewall.request", Map.of("requestId", id, "text", "é".repeat(512)),
                "event.files.changed", Map.of("area", "tasks"),
                "event.services.status",
                    Map.of("name", "web_01", "state", "running", "since", "2026-12-01T09:00:00Z"),
                "firewall.result", Map.of("requestId", id, "text", "é".repeat(32768)))
            .entrySet()) {
      codec.encode(entry.getKey(), null, entry.getValue(), Instant.now());
      assertThatThrownBy(() -> codec.encode(entry.getKey(), id, entry.getValue(), Instant.now()))
          .isInstanceOf(ProtocolException.class);
    }
    for (var payload :
        List.of(
            Map.of("requestId", "invalid", "text", "ok"),
            Map.of("requestId", id, "text", "é".repeat(513)),
            Map.of("requestId", id, "text", 42),
            Map.of("text", "ok"))) {
      assertThatThrownBy(() -> codec.encode("event.firewall.request", null, payload, Instant.now()))
          .isInstanceOf(ProtocolException.class);
    }
    for (var payload : List.of(Map.of(), Map.of("area", 1), Map.of("area", "secrets"))) {
      assertThatThrownBy(() -> codec.encode("event.files.changed", null, payload, Instant.now()))
          .isInstanceOf(ProtocolException.class);
    }
    for (String name : List.of("", "../web", "a".repeat(64), "web.sh")) {
      assertThatThrownBy(
              () ->
                  codec.encode(
                      "event.services.status",
                      null,
                      Map.of("name", name, "state", "running", "since", "2026-12-01T09:00:00Z"),
                      Instant.now()))
          .isInstanceOf(ProtocolException.class);
    }
    for (var payload :
        List.of(
            Map.of("name", "web", "state", "ready", "since", "2026-12-01T09:00:00Z"),
            Map.of("name", "web", "state", "running", "since", "2026-12-01T09:00:00+00:00"),
            Map.of("name", "web", "state", "running"))) {
      assertThatThrownBy(() -> codec.encode("event.services.status", null, payload, Instant.now()))
          .isInstanceOf(ProtocolException.class);
    }
    assertThatThrownBy(
            () ->
                codec.encode(
                    "firewall.result",
                    null,
                    Map.of("requestId", id, "text", "é".repeat(32769)),
                    Instant.now()))
        .isInstanceOf(ProtocolException.class);
    assertThatThrownBy(
            () ->
                codec.encode(
                    "event.firewall.request", null, Map.of("requestId", id), Instant.now()))
        .isInstanceOf(ProtocolException.class);
  }

  @Test
  void harnessEventsValidateIdentifiersSafeRevisionsBooleanReadinessAndCorrelation() {
    var id = "01KBDYKGM00000000000000001";
    var completion = Map.of("sessionId", "s".repeat(100), "messageId", "m".repeat(100));
    var profile =
        Map.of("revision", 9007199254740991L, "provider", "openai-chatgpt", "live", false);
    codec.encode("event.harness.completion", null, completion, Instant.now());
    codec.encode(
        "event.harness.completion",
        null,
        Map.of("sessionId", "🌍".repeat(100), "messageId", "msg_1"),
        Instant.now());
    codec.encode("event.harness.profile", null, profile, Instant.now());
    assertThatThrownBy(
            () -> codec.encode("event.harness.completion", id, completion, Instant.now()))
        .isInstanceOf(ProtocolException.class);
    assertThatThrownBy(() -> codec.encode("event.harness.profile", id, profile, Instant.now()))
        .isInstanceOf(ProtocolException.class);
    for (var payload :
        List.of(
            Map.of(),
            Map.of("sessionId", "ses_1"),
            Map.of("sessionId", 1, "messageId", "msg_1"),
            Map.of("sessionId", "", "messageId", "msg_1"),
            Map.of("sessionId", "ses_1", "messageId", "m".repeat(101)),
            Map.of("sessionId", "s".repeat(101), "messageId", "msg_1"),
            Map.of("sessionId", "🌍".repeat(101), "messageId", "msg_1"),
            Map.of("sessionId", "ses_1", "messageId", "msg_\0"))) {
      assertThatThrownBy(
              () -> codec.encode("event.harness.completion", null, payload, Instant.now()))
          .isInstanceOf(ProtocolException.class);
    }
    for (var revision : List.of(-1, 0.0, "1", 9007199254740992L)) {
      assertThatThrownBy(
              () ->
                  codec.encode(
                      "event.harness.profile",
                      null,
                      Map.of("revision", revision, "provider", "openrouter", "live", true),
                      Instant.now()))
          .isInstanceOf(ProtocolException.class);
    }
    for (var payload :
        List.of(
            Map.of(),
            Map.of("revision", 1, "provider", "openrouter"),
            Map.of("revision", 1, "provider", "", "live", true),
            Map.of("revision", 1, "provider", "../openrouter", "live", true),
            Map.of("revision", 1, "provider", "p".repeat(101), "live", true),
            Map.of("revision", 1, "provider", "openrouter", "live", "true"))) {
      assertThatThrownBy(() -> codec.encode("event.harness.profile", null, payload, Instant.now()))
          .isInstanceOf(ProtocolException.class);
    }
  }

  @Test
  void sharedValidAndInvalidEnvelopes() {
    for (var vector : ProtocolVectors.ALL.path("envelopes")) {
      var bytes = vector.path("json").asText().getBytes(StandardCharsets.UTF_8);
      if (vector.path("valid").asBoolean()) {
        var envelope = codec.decode(bytes);
        codec.validate(envelope);
        if (vector.has("dispatchError"))
          assertThat(EnvelopeCodec.TYPES).doesNotContain(envelope.type());
      } else {
        assertThatThrownBy(() -> codec.validate(codec.decode(bytes)))
            .as(vector.path("name").asText())
            .isInstanceOfSatisfying(
                ProtocolException.class,
                e -> {
                  assertThat(e.closeCode()).isEqualTo(vector.path("closeCode").asInt());
                  assertThat(e.code()).isEqualTo(vector.path("errorCode").asText());
                  assertThat(e.silent()).isEqualTo(vector.path("silent").asBoolean());
                });
      }
    }
  }

  @Test
  void refusesBomMalformedUtf8AndNonFiniteJson() {
    for (var bytes :
        new byte[][] {
          {(byte) 0xc3, 0x28},
          "\ufeff{}".getBytes(StandardCharsets.UTF_8),
          "{\"x\":NaN}".getBytes(StandardCharsets.UTF_8),
          "{\"x\":Infinity}".getBytes(StandardCharsets.UTF_8)
        })
      assertThatThrownBy(() -> codec.decode(bytes))
          .isInstanceOfSatisfying(
              ProtocolException.class, e -> assertThat(e.closeCode()).isEqualTo(1007));
  }

  @Test
  void generatedIdsHave48BitTimeAndFreshRandomness() {
    var now = Instant.parse("2026-12-01T09:00:00.123Z");
    var ids = new HashSet<String>();
    for (int i = 0; i < 1000; i++) {
      var frame =
          FrameCodec.decode(codec.encode("ack", "01KBDYKGM00000000000000001", Map.of(), now));
      var envelope = codec.decode(frame.payload());
      assertThat(envelope.id()).matches("[0-7][0-9A-HJKMNP-TV-Z]{25}");
      long millis = 0;
      for (int j = 0; j < 10; j++)
        millis =
            (millis << 5) | "0123456789ABCDEFGHJKMNPQRSTVWXYZ".indexOf(envelope.id().charAt(j));
      assertThat(millis).isEqualTo(now.toEpochMilli());
      assertThat(ids.add(envelope.id())).isTrue();
    }
  }

  @Test
  void unknownFieldsAreAdditiveButNullOptionalObjectsAndSafeIntegersAreChecked() {
    var valid = heartbeat();
    valid.put("future", "ignored");
    ObjectNode payload = (ObjectNode) valid.path("payload");
    payload.putNull("supervisor");
    payload.putNull("firewallReport");
    accept(valid);
    for (var field : new String[] {"observedRevision", "clockOffsetMs", "harness"}) {
      var invalid = valid.deepCopy();
      ((ObjectNode) invalid.path("payload")).remove(field);
      refuse(invalid);
    }
    payload.put("observedRevision", 9007199254740992L);
    refuse(valid);
    payload.put("observedRevision", 0);
    payload.put("clockOffsetMs", -9007199254740992L);
    refuse(valid);
    payload.put("clockOffsetMs", 0);
    payload.put("observedRevision", 0.0);
    refuse(valid);
    payload.put("observedRevision", 0);
    payload.put("memory", "bad");
    refuse(valid);
    payload.set(
        "memory", ProtocolVectors.JSON.readTree("{\"totalBytes\":100,\"availableBytes\":101}"));
    refuse(valid);
    payload.remove("memory");
    payload.set(
        "supervisor",
        ProtocolVectors.JSON.readTree(
            "{\"installed\":\"\",\"desired\":\"\",\"state\":\"future\",\"time\":\"2026-12-01T09:00:00Z\"}"));
    accept(valid);
    ((ObjectNode) payload.path("supervisor")).put("failure", 3);
    refuse(valid);
    payload.remove("supervisor");
    ((ObjectNode) payload.path("harness")).put("running", false);
    refuse(valid);
  }

  @Test
  void validatesFirewallRulesAndTheTransitionalHeartbeatResult() {
    var root = heartbeat();
    var p = (ObjectNode) root.path("payload");
    for (String rule :
        new String[] {
          "{\"protocol\":\"tcp\",\"port\":\"80-443\",\"sourceIps\":[\"10.0.0.0/8\",\"2001:db8::/32\"]}",
          "{\"protocol\":\"icmp\",\"sourceIps\":[]}"
        }) {
      p.set(
          "firewallReport",
          ProtocolVectors.JSON.readTree("{\"state\":\"applied\",\"rules\":[" + rule + "]}"));
      accept(root);
    }
    for (String rule :
        new String[] {
          "{\"protocol\":\"tcp\",\"port\":80,\"sourceIps\":[]}",
          "{\"protocol\":\"tcp\",\"port\":\"443-80\",\"sourceIps\":[]}",
          "{\"protocol\":\"tcp\",\"port\":\"0\",\"sourceIps\":[]}",
          "{\"protocol\":\"icmp\",\"port\":\"80\",\"sourceIps\":[]}",
          "{\"protocol\":\"udp\",\"port\":\"53\",\"sourceIps\":[\"example.com\"]}",
          "{\"protocol\":\"udp\",\"port\":\"53\",\"sourceIps\":[\"10.0.0.1/8\"]}"
        }) {
      p.set(
          "firewallReport",
          ProtocolVectors.JSON.readTree("{\"state\":\"applied\",\"rules\":[" + rule + "]}"));
      refuse(root);
    }
    var nullable = new HashMap<String, Object>();
    nullable.put("status", null);
    nullable.put("firewall", null);
    assertThat(
            codec.decode(
                FrameCodec.decode(
                        codec.encode(
                            "heartbeat.result", root.path("id").asText(), nullable, Instant.now()))
                    .payload()))
        .isNotNull();
  }

  private ObjectNode heartbeat() {
    var root =
        (ObjectNode)
            ProtocolVectors.JSON
                .readTree(ProtocolVectors.ALL.path("envelopes").get(0).path("json").asText())
                .deepCopy();
    root.put("type", "heartbeat");
    root.set(
        "payload",
        ProtocolVectors.ALL
            .path("frames")
            .get(1)
            .path("decoded")
            .path("envelope")
            .path("payload")
            .deepCopy());
    return root;
  }

  private void accept(JsonNode node) {
    codec.validate(codec.decode(ProtocolVectors.JSON.writeValueAsBytes(node)));
  }

  private void refuse(JsonNode node) {
    assertThatThrownBy(() -> accept(node)).isInstanceOf(ProtocolException.class);
  }
}
