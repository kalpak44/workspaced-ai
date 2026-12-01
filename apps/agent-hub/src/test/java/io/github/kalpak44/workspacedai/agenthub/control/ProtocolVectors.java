package io.github.kalpak44.workspacedai.agenthub.control;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

final class ProtocolVectors {
  static final JsonMapper JSON = JsonMapper.builder().build();
  static final JsonNode ALL = read();

  private ProtocolVectors() {}

  private static JsonNode read() {
    try {
      var root = Path.of("").toAbsolutePath();
      while (root != null) {
        var path = root.resolve("docs/agent-protocol-vectors.json");
        if (Files.exists(path)) return JSON.readTree(Files.readAllBytes(path));
        root = root.getParent();
      }
      throw new IllegalStateException("Shared agent protocol vectors were not found");
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }
}
