package io.github.kalpak44.workspacedai.agenthub.events;

import tools.jackson.databind.JsonNode;

/** Events carry routing hints only; usage and readiness are read back by the API. */
public final class HarnessEventPayloads {
  private HarnessEventPayloads() {}

  public static boolean completion(JsonNode payload) {
    return boundedText(payload.path("sessionId")) && boundedText(payload.path("messageId"));
  }

  public static boolean profile(JsonNode payload) {
    var revision = payload.path("revision");
    return revision.isIntegralNumber()
        && revision.canConvertToLong()
        && revision.asLong() >= 0
        && revision.asLong() <= 9007199254740991L
        && identifier(payload.path("provider"))
        && payload.path("live").isBoolean();
  }

  private static boolean boundedText(JsonNode value) {
    if (!value.isTextual()) return false;
    var text = value.asText();
    return !text.isEmpty() && text.codePointCount(0, text.length()) <= 100 && text.indexOf(0) < 0;
  }

  private static boolean identifier(JsonNode value) {
    return value.isTextual() && value.asText().matches("[A-Za-z0-9][A-Za-z0-9_-]{0,99}");
  }
}
