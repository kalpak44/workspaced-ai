package io.github.kalpak44.workspacedai.api.compute;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Answers as the VM manager does, keeping VMs in memory, so the client is tested against the real
 * request and response shapes without the service. Setting {@link #status} makes every route answer
 * with it and {@link #detail} instead.
 */
class FakeVmManager implements AutoCloseable {

  private static final JsonMapper JSON = JsonMapper.builder().build();

  static final String OPTIONS =
      """
      [{"serverType":"cx23","isDefault":true,"cores":2,"memoryGb":4.0,"diskGb":40,
        "cpuType":"shared","architecture":"x86","location":"nbg1",
        "monthlyNet":5.49,"monthlyGross":6.59,"recommended":true,"available":true},
       {"serverType":"cx33","isDefault":false,"cores":4,"memoryGb":8.0,"diskGb":80,
        "cpuType":"shared","architecture":"x86","location":"nbg1",
        "monthlyNet":8.49,"monthlyGross":10.19,"recommended":true,"available":true},
       {"serverType":"cpx22","isDefault":false,"cores":2,"memoryGb":4.0,"diskGb":80,
        "cpuType":"shared","architecture":"x86","location":"nbg1",
        "monthlyNet":19.49,"monthlyGross":23.39,"recommended":false,"available":false}]
      """;

  static final String METRICS =
      """
      {"cores":2,"memoryGb":4.0,"timestamps":["2026-11-14T10:00:00Z","2026-11-14T10:01:00Z"],
       "series":{"cpu":[12.5,null],"networkInBytes":[100.0,200.0]},
       "memory":{"totalBytes":4096,"availableBytes":1024,"reportedAt":"2026-11-14T10:01:10Z"}}
      """;

  private final HttpServer server;
  final Map<UUID, ObjectNode> vms = new ConcurrentHashMap<>();
  final List<JsonNode> creates = new CopyOnWriteArrayList<>();
  final List<UUID> restarts = new CopyOnWriteArrayList<>();
  final List<String> powerActions = new CopyOnWriteArrayList<>();
  final Map<UUID, Map<String, String>> secrets = new ConcurrentHashMap<>();
  final Map<UUID, JsonNode> firewalls = new ConcurrentHashMap<>();
  final Set<UUID> secretCapabilities = ConcurrentHashMap.newKeySet();
  volatile String ownershipBody;
  volatile int status = 0;
  volatile String detail = "";

  FakeVmManager() {
    try {
      server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    server.createContext("/api/v1/vm-options", e -> answer(e, 200, OPTIONS));
    server.createContext("/api/v1/vms", this::vms);
    server.start();
  }

  private void vms(HttpExchange exchange) throws IOException {
    var path = exchange.getRequestURI().getPath();
    if (path.endsWith("/secret-ownership")) {
      var id = UUID.fromString(path.split("/")[4]);
      answer(
          exchange,
          200,
          ownershipBody != null
              ? ownershipBody
              : "{\"known\":"
                  + secretCapabilities.contains(id)
                  + ",\"migrated\":false,\"names\":[]}");
      return;
    }
    if (path.endsWith("/firewall")) {
      firewall(exchange, UUID.fromString(path.split("/")[4]));
      return;
    }
    switch (exchange.getRequestMethod()) {
      case "GET" -> {
        if (path.contains("/secrets")) {
          answer(exchange, 405, "{}");
          return;
        }
        if (path.endsWith("/events")) {
          events(exchange);
          return;
        }
        if (path.endsWith("/metrics")) {
          var known = exchange.getRequestURI().getQuery().matches("range=(live|1h|24h|7d|30d)");
          answer(
              exchange,
              known ? 200 : 400,
              known ? METRICS : "{\"detail\":\"range is not offered\"}");
          return;
        }
        var query = exchange.getRequestURI().getQuery();
        var workspace = query == null ? null : query.replace("workspaceId=", "");
        var list = JSON.createArrayNode();
        vms.values().stream()
            .filter(vm -> workspace == null || vm.path("workspaceId").asString().equals(workspace))
            .forEach(list::add);
        answer(exchange, 200, list.toString());
      }
      case "PUT" -> {
        if (!path.endsWith("/secrets/provider-key")) {
          answer(exchange, 405, "{}");
          return;
        }
        var id = UUID.fromString(path.split("/")[4]);
        if (!vms.containsKey(id)) {
          answer(exchange, 404, "{}");
          return;
        }
        var value = JSON.readTree(exchange.getRequestBody()).path("value").asString();
        secrets
            .computeIfAbsent(id, _ -> new ConcurrentHashMap<>())
            .put("OPENROUTER_API_KEY", value);
        answer(exchange, 204, "");
      }
      case "POST" -> {
        if (path.endsWith("/secrets")) {
          var id = UUID.fromString(path.split("/")[4]);
          var request = JSON.readTree(exchange.getRequestBody());
          var name = request.path("name").asString();
          var kept = secrets.computeIfAbsent(id, _ -> new ConcurrentHashMap<>());
          if (kept.containsKey(name)) {
            answer(exchange, 409, "{\"detail\":\"the VM already has a secret " + name + "\"}");
            return;
          }
          kept.put(name, request.path("value").asString());
          answer(exchange, 201, "{\"name\":\"" + name + "\",\"system\":false}");
          return;
        }
        if (path.endsWith("/stop") || path.endsWith("/start")) {
          var id = UUID.fromString(path.split("/")[4]);
          powerActions.add(path.substring(path.lastIndexOf('/') + 1) + " " + id);
          var vm = vms.get(id);
          answer(exchange, vm == null ? 404 : 202, vm == null ? "{}" : vm.toString());
          return;
        }
        if (path.endsWith("/restart")) {
          var id = UUID.fromString(path.split("/")[4]);
          restarts.add(id);
          var vm = vms.get(id);
          answer(exchange, vm == null ? 404 : 202, vm == null ? "{}" : vm.toString());
          return;
        }
        var request = JSON.readTree(exchange.getRequestBody());
        creates.add(request);
        var type = request.path("serverType").asString("cx23");
        if (type.equals("cpx22")) {
          answer(exchange, 409, "{\"detail\":\"server type cpx22 is unavailable right now\"}");
          return;
        }
        if (!type.equals("cx23") && !type.equals("cx33")) {
          answer(
              exchange,
              400,
              "{\"detail\":\"server type " + type + " is not offered; choose one of cx23, cx33\"}");
          return;
        }
        var existing =
            vms.values().stream()
                .filter(vm -> vm.path("workspaceId").equals(request.path("workspaceId")))
                .findFirst();
        if (existing.isPresent()) {
          answer(exchange, 200, existing.get().toString());
          return;
        }
        var vm = JSON.createObjectNode();
        var id = UUID.randomUUID();
        vm.put("id", id.toString());
        vm.set("workspaceId", request.path("workspaceId"));
        vm.set("userId", request.path("userId"));
        vm.put("serverType", type);
        vm.put("serverId", 42);
        vm.put("status", "PROVISIONING");
        vm.put("ipv4", "203.0.113.10");
        vm.put("ipv6", "2001:db8::1");
        vm.put("hostname", id + ".vm.example.com");
        vms.put(id, vm);
        answer(exchange, 201, vm.toString());
      }
      case "DELETE" -> {
        if (path.contains("/secrets/")) {
          var parts = path.split("/");
          var kept = secrets.getOrDefault(UUID.fromString(parts[4]), Map.of());
          answer(
              exchange,
              kept.containsKey(parts[6]) && kept.remove(parts[6]) != null ? 204 : 404,
              "");
          return;
        }
        var id = UUID.fromString(path.substring(path.lastIndexOf('/') + 1));
        answer(exchange, vms.remove(id) == null ? 404 : 204, "");
      }
      default -> answer(exchange, 405, "{}");
    }
  }

  // Answers what it was given, as the VM manager does once it has normalized it; a port of 0 is
  // refused the way the VM manager refuses one.
  private void firewall(HttpExchange exchange, UUID id) throws IOException {
    if (!vms.containsKey(id)) {
      answer(exchange, 404, "{}");
      return;
    }
    if (exchange.getRequestMethod().equals("PUT")) {
      var request = JSON.readTree(exchange.getRequestBody());
      if (request.toString().contains("\"port\":\"0\"")) {
        answer(exchange, 400, "{\"detail\":\"ports run from 1 to 65535\"}");
        return;
      }
      firewalls.put(id, request);
    }
    answer(exchange, 200, firewalls.getOrDefault(id, JSON.readTree("{\"rules\":[]}")).toString());
  }

  /** One status event per VM, as the stream opens with, then the stream ends. */
  private void events(HttpExchange exchange) throws IOException {
    var body = new StringBuilder(":keepalive\n\n");
    vms.values().forEach(vm -> body.append("event:status\ndata:").append(vm).append("\n\n"));
    exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
    answer(exchange, 200, body.toString());
  }

  private void answer(HttpExchange exchange, int code, String body) throws IOException {
    var effective = status == 0 ? code : status;
    var text = status == 0 ? body : "{\"detail\":\"" + detail + "\"}";
    var bytes = text.getBytes(StandardCharsets.UTF_8);
    exchange.sendResponseHeaders(effective, bytes.length == 0 ? -1 : bytes.length);
    if (bytes.length > 0) {
      exchange.getResponseBody().write(bytes);
    }
    exchange.close();
  }

  URI url() {
    return URI.create("http://localhost:" + server.getAddress().getPort() + "/api/v1");
  }

  @Override
  public void close() {
    server.stop(0);
  }
}
