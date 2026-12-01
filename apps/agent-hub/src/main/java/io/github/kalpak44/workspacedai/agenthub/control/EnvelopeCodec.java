package io.github.kalpak44.workspacedai.agenthub.control;

import io.github.kalpak44.workspacedai.agenthub.events.HarnessEventPayloads;
import java.net.InetAddress;
import java.nio.ByteBuffer;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HexFormat;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;
import org.springframework.stereotype.Component;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/** Strict UTF-8/JSON envelopes, with validation for the negotiated catalogue. */
@Component
public final class EnvelopeCodec {
  public static final Set<String> EVENT_TYPES =
      Set.of(
          "event.firewall.request",
          "event.files.changed",
          "event.services.status",
          "event.task.due",
          "event.harness.completion",
          "event.harness.profile");
  public static final Set<String> TYPES =
      Set.of(
          "hello",
          "welcome",
          "heartbeat",
          "heartbeat.result",
          "reconnect",
          "ack",
          "error",
          "state.applied",
          "state.desired",
          "event.firewall.request",
          "event.files.changed",
          "event.services.status",
          "event.task.due",
          "event.harness.completion",
          "event.harness.profile",
          "firewall.result",
          "secrets.put",
          "secrets.delete",
          "secrets.list",
          "secrets.list.result");
  private static final long SAFE = 9007199254740991L;
  private final JsonMapper json =
      JsonMapper.builder()
          .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
          .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
          .build();

  public record Envelope(String id, String type, String re, JsonNode payload) {}

  public record Message(String type, JsonNode payload) {}

  private JsonNode read(byte[] bytes) {
    JsonNode root;
    try {
      var text =
          StandardCharsets.UTF_8
              .newDecoder()
              .onMalformedInput(CodingErrorAction.REPORT)
              .onUnmappableCharacter(CodingErrorAction.REPORT)
              .decode(ByteBuffer.wrap(bytes))
              .toString();
      if (text.startsWith("\ufeff")) throw new IllegalArgumentException();
      root = json.readTree(text);
    } catch (Exception _) {
      throw failure(1007, "invalid_payload", null, true);
    }
    return root;
  }

  public Message message(byte[] bytes) {
    var root = read(bytes);
    if (root == null
        || !root.isObject()
        || !Set.of(
                "firewall.result", "state.desired", "secrets.put", "secrets.delete", "secrets.list")
            .contains(root.path("type").asText(""))
        || !root.path("payload").isObject()) throw failure(0, "invalid_payload", null, false);
    validate(new Envelope(null, root.path("type").asText(), null, root.path("payload")));
    return new Message(root.path("type").asText(), root.path("payload"));
  }

  public Envelope decode(byte[] bytes) {
    var root = read(bytes);
    if (root == null || !root.isObject() || !ulid(root.path("id")))
      throw failure(1007, "invalid_payload", null, true);
    String id = root.path("id").asText();
    boolean silent = Set.of("ack", "error").contains(root.path("type").asText(""));
    var v = root.path("v");
    if (v.isIntegralNumber() && !v.equals(json.valueToTree(1)))
      throw failure(1002, "unsupported_version", id, silent);
    if (!v.isIntegralNumber()
        || v.asInt() != 1
        || !text(root.path("type"))
        || !utc(root.path("ts"))
        || !root.has("re")
        || !(root.path("re").isNull() || ulid(root.path("re")))
        || !root.path("payload").isObject()) throw failure(0, "invalid_payload", id, silent);
    return new Envelope(
        id,
        root.path("type").asText(),
        root.path("re").isNull() ? null : root.path("re").asText(),
        root.path("payload"));
  }

  public void validate(Envelope e) {
    var p = e.payload();
    boolean valid =
        switch (e.type()) {
          case "hello" ->
              e.re() == null
                  && text(p.path("supervisorVersion"))
                  && strings(p.path("capabilities"))
                  && integer(p.path("observedRevision"), 0, SAFE)
                  && text(p.path("bootId"))
                  && uuid(p.path("bootId").asText());
          case "heartbeat" ->
              e.re() == null
                  && integer(p.path("observedRevision"), 0, SAFE)
                  && integer(p.path("clockOffsetMs"), -SAFE, SAFE)
                  && harness(p.path("harness"))
                  && optional(p, "memory", this::memory)
                  && optional(p, "firewallReport", this::firewall)
                  && optional(p, "supervisor", this::supervisor);
          case "welcome" ->
              e.re() != null
                  && utc(p.path("serverTime"))
                  && integer(p.path("heartbeatSeconds"), 1, SAFE)
                  && strings(p.path("features"));
          case "heartbeat.result" ->
              e.re() != null
                  && nullableText(p, "status")
                  && p.has("firewall")
                  && (p.path("firewall").isNull() || rules(p.path("firewall")));
          case "state.desired" -> e.re() == null && StatePayloads.desired(p, this::rules);
          case "state.applied" -> StatePayloads.applied(p);
          case "reconnect" -> e.re() == null && integer(p.path("afterMs"), 0, 60000);
          case "ack" -> e.re() != null;
          case "event.task.due" -> e.re() == null && task(p);
          case "event.firewall.request" ->
              e.re() == null && ulid(p.path("requestId")) && boundedText(p.path("text"), 1024);
          case "event.files.changed" ->
              e.re() == null
                  && Set.of("tasks", "instructions", "services", "variables")
                      .contains(p.path("area").asText(""));
          case "event.services.status" ->
              e.re() == null
                  && text(p.path("name"))
                  && p.path("name").asText().matches("[A-Za-z0-9][A-Za-z0-9_-]{0,62}")
                  && Set.of("running", "exited", "stopped").contains(p.path("state").asText(""))
                  && utc(p.path("since"));
          case "event.harness.completion" -> e.re() == null && HarnessEventPayloads.completion(p);
          case "event.harness.profile" -> e.re() == null && HarnessEventPayloads.profile(p);
          case "firewall.result" ->
              e.re() == null && ulid(p.path("requestId")) && boundedText(p.path("text"), 65536);
          case "secrets.put" ->
              e.re() == null
                  && SecretPayloads.name(p.path("name"))
                  && boundedText(p.path("value"), 65536)
                  && !p.path("value").asText().contains("\0");
          case "secrets.delete" -> e.re() == null && SecretPayloads.name(p.path("name"));
          case "secrets.list" -> e.re() == null && p.isEmpty();
          case "secrets.list.result" -> e.re() != null && SecretPayloads.hashes(p.path("names"));
          case "error" ->
              e.re() != null
                  && text(p.path("code"))
                  && text(p.path("message"))
                  && p.path("message").asText().getBytes(StandardCharsets.UTF_8).length <= 1024
                  && (!p.has("retryAfterMs") || integer(p.path("retryAfterMs"), 0, 60000));
          default -> true;
        };
    if (!valid)
      throw failure(0, "invalid_payload", e.id(), Set.of("ack", "error").contains(e.type()));
  }

  public ByteBuffer encode(String type, String re, Object payload, Instant now) {
    return encode(Ulids.next(now), type, re, payload, now);
  }

  public ByteBuffer encode(String id, String type, String re, Object payload, Instant now) {
    ObjectNode node = json.createObjectNode();
    node.put("v", 1).put("id", id).put("type", type).put("ts", now.toString());
    if (re == null) node.putNull("re");
    else node.put("re", re);
    node.set("payload", json.valueToTree(payload));
    byte[] bytes = json.writeValueAsBytes(node);
    validate(decode(bytes));
    return FrameCodec.encode(new FrameCodec.Frame(0, 0, bytes));
  }

  private boolean task(JsonNode p) {
    if (!text(p.path("task"))
        || !p.path("task").asText().matches("[A-Za-z0-9][A-Za-z0-9_-]{0,62}")
        || !utc(p.path("minute"))
        || !boundedText(p.path("prompt"), 65536)
        || !text(p.path("sha256"))
        || !p.path("sha256").asText().matches("[0-9a-f]{64}")) return false;
    var minute = Instant.parse(p.path("minute").asText());
    if (!minute.equals(minute.truncatedTo(ChronoUnit.MINUTES))
        || p.path("minute").asText().contains("T24:")) return false;
    try {
      var hash =
          MessageDigest.getInstance("SHA-256")
              .digest(p.path("prompt").asText().getBytes(StandardCharsets.UTF_8));
      return HexFormat.of().formatHex(hash).equals(p.path("sha256").asText());
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 unavailable", e);
    }
  }

  private boolean harness(JsonNode n) {
    return n.isObject()
        && n.path("running").isBoolean()
        && n.path("healthy").isBoolean()
        && (!n.path("healthy").asBoolean() || n.path("running").asBoolean())
        && nullableText(n, "imageId");
  }

  private boolean memory(JsonNode n) {
    return n.isObject()
        && integer(n.path("totalBytes"), 1, SAFE)
        && integer(n.path("availableBytes"), 0, n.path("totalBytes").asLong());
  }

  private boolean firewall(JsonNode n) {
    return n.isObject()
        && Set.of("applied", "failed").contains(n.path("state").asText(""))
        && rules(n.path("rules"));
  }

  private boolean rules(JsonNode n) {
    if (!n.isArray() || n.size() > 50) return false;
    for (var r : n) {
      var protocol = r.path("protocol").asText("");
      if (!r.isObject()
          || !Set.of("tcp", "udp", "icmp").contains(protocol)
          || !strings(r.path("sourceIps"))
          || r.path("sourceIps").size() > 20) return false;
      if (protocol.equals("icmp")) {
        if (r.has("port") && !r.path("port").isNull()) return false;
      } else if (!port(r.path("port"))) return false;
      for (var source : r.path("sourceIps")) if (!sourceIp(source.asText())) return false;
    }
    return true;
  }

  private static boolean port(JsonNode n) {
    if (!text(n) || !n.asText().matches("[0-9]{1,5}(-[0-9]{1,5})?")) return false;
    var parts = n.asText().split("-");
    int first = Integer.parseInt(parts[0]);
    int last = Integer.parseInt(parts[parts.length - 1]);
    return first >= 1 && last <= 65535 && first <= last;
  }

  private static boolean sourceIp(String value) {
    try {
      var parts = value.split("/", -1);
      if (parts.length > 2 || !parts[0].matches("[0-9a-fA-F:.]+")) return false;
      if (!parts[0].contains(":")) {
        var octets = parts[0].split("\\.", -1);
        if (octets.length != 4) return false;
        for (var octet : octets)
          if (!octet.matches("0|[1-9][0-9]{0,2}") || Integer.parseInt(octet) > 255) return false;
      }
      byte[] address = InetAddress.getByName(parts[0]).getAddress();
      // InetAddress returns four bytes for IPv4-mapped IPv6 literals; their CIDR width is 128.
      if (parts[0].contains(":") && address.length == 4) {
        var mapped = new byte[16];
        mapped[10] = (byte) 0xff;
        mapped[11] = (byte) 0xff;
        System.arraycopy(address, 0, mapped, 12, 4);
        address = mapped;
      }
      if (parts.length == 1) return true;
      if (!parts[1].matches("[0-9]{1,3}")) return false;
      int bits = Integer.parseInt(parts[1]);
      if (bits > address.length * 8) return false;
      for (int bit = bits; bit < address.length * 8; bit++)
        if ((address[bit / 8] & 0xff & (1 << (7 - bit % 8))) != 0) return false;
      return true;
    } catch (Exception _) {
      return false;
    }
  }

  private boolean supervisor(JsonNode n) {
    return n.isObject()
        && text(n.path("installed"))
        && text(n.path("desired"))
        && text(n.path("state"))
        && utc(n.path("time"))
        && (!n.has("failure") || text(n.path("failure")));
  }

  private static boolean optional(JsonNode n, String key, Predicate<JsonNode> check) {
    return !n.has(key) || n.path(key).isNull() || check.test(n.path(key));
  }

  private static boolean nullableText(JsonNode n, String key) {
    return n.has(key) && (n.path(key).isNull() || text(n.path(key)));
  }

  private static boolean text(JsonNode n) {
    return n.isString();
  }

  private static boolean boundedText(JsonNode n, int bytes) {
    return text(n) && n.asText().getBytes(StandardCharsets.UTF_8).length <= bytes;
  }

  private static boolean strings(JsonNode n) {
    if (!n.isArray()) return false;
    for (var v : n) if (!text(v)) return false;
    return true;
  }

  private static boolean integer(JsonNode n, long min, long max) {
    return n.isIntegralNumber() && n.canConvertToLong() && n.asLong() >= min && n.asLong() <= max;
  }

  private static boolean ulid(JsonNode n) {
    return text(n) && n.asText().matches("[0-7][0-9A-HJKMNP-TV-Z]{25}");
  }

  private static boolean uuid(String value) {
    try {
      return UUID.fromString(value).toString().equalsIgnoreCase(value);
    } catch (IllegalArgumentException _) {
      return false;
    }
  }

  private static boolean utc(JsonNode n) {
    if (!text(n) || !n.asText().matches("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}(\\.\\d{1,9})?Z"))
      return false;
    try {
      Instant.parse(n.asText());
      return true;
    } catch (RuntimeException _) {
      return false;
    }
  }

  private static ProtocolException failure(int close, String code, String re, boolean silent) {
    return new ProtocolException(close, code, re, silent);
  }
}
