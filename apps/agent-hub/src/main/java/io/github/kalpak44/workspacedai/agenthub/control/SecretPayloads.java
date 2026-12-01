package io.github.kalpak44.workspacedai.agenthub.control;

import java.util.Set;
import tools.jackson.databind.JsonNode;

final class SecretPayloads {
  private SecretPayloads() {}

  static boolean name(JsonNode name) {
    var value = name.asText("");
    return name.isString()
        && value.matches("[A-Za-z_][A-Za-z0-9_]{0,99}")
        && !value.startsWith("OPENCODE_")
        && !Set.of(
                "OPENROUTER_API_KEY",
                "OPENROUTER_BASE_URL",
                "OPENAI_API_KEY",
                "OPENAI_BASE_URL",
                "DEEPSEEK_API_KEY",
                "DEEPSEEK_BASE_URL",
                "WORKSPACED_AI_PROVIDER",
                "WORKSPACE_HOSTNAME",
                "WORKSPACE_IP",
                "USER_TIMEZONE")
            .contains(value);
  }

  static boolean hashes(JsonNode names) {
    if (!names.isArray() || names.size() > 50) return false;
    String previous = "";
    for (var entry : names) {
      if (!name(entry.path("name"))
          || !entry.path("sha256").isString()
          || !entry.path("sha256").asText().matches("[0-9a-f]{64}")) return false;
      var current = entry.path("name").asText();
      if (current.compareTo(previous) <= 0) return false;
      previous = current;
    }
    return true;
  }
}
