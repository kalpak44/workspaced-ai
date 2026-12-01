package io.github.kalpak44.workspacedai.agenthub.control;

import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.function.Predicate;
import tools.jackson.databind.JsonNode;

final class StatePayloads {
  private static final long SAFE = 9007199254740991L;

  private StatePayloads() {}

  static boolean applied(JsonNode p) {
    return integer(p.path("revision"), 1)
        && Set.of("ok", "failed").contains(p.path("result").asText(""))
        && (!p.has("detail")
            || (p.path("detail").isString()
                && p.path("detail").asText().getBytes(StandardCharsets.UTF_8).length <= 1024));
  }

  static boolean desired(JsonNode p, Predicate<JsonNode> rules) {
    var harness = p.path("harness");
    var firewall = p.path("firewall");
    return integer(p.path("revision"), 1)
        && harness.isObject()
        && harness.path("image").isString()
        && !harness.path("image").asText().isBlank()
        && environment(harness.path("environment"))
        && integer(harness.path("restartGeneration"), 0)
        && p.has("firewall")
        && (firewall.isNull() || (firewall.isObject() && rules.test(firewall.path("rules"))))
        && p.path("tasks").isObject()
        && p.path("tasks").path("enabled").isBoolean();
  }

  private static boolean environment(JsonNode values) {
    if (!values.isObject()) return false;
    for (var entry : values.properties()) {
      if (!entry.getKey().matches("[A-Za-z_][A-Za-z0-9_]*") || !entry.getValue().isString())
        return false;
    }
    return true;
  }

  private static boolean integer(JsonNode n, long minimum) {
    return n.isIntegralNumber()
        && n.canConvertToLong()
        && n.asLong() >= minimum
        && n.asLong() <= SAFE;
  }
}
