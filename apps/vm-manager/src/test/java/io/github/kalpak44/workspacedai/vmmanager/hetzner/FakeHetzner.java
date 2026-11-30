package io.github.kalpak44.workspacedai.vmmanager.hetzner;

import static io.github.kalpak44.workspacedai.vmmanager.QueryParameters.lastValue;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Answers as the Hetzner Cloud API does, so no test calls the real one: /server_types in two pages
 * (a trimmed copy of a real answer), /servers listed by label, created and deleted in memory, and
 * /firewalls listed by label, created, given rules and deleted in memory. Setting {@link #status}
 * makes every route answer with it instead.
 */
public class FakeHetzner implements AutoCloseable {

  static final String PAGE_1 =
      """
      {"server_types":[
        {"name":"cx23","cores":2,"memory":4.0,"disk":40,"cpu_type":"shared",
         "architecture":"x86","deprecation":null,
         "prices":[{"location":"nbg1","price_monthly":{"net":"5.4900000000","gross":"6.5880000000000000"}},
                   {"location":"hel1","price_monthly":{"net":"5.4900000000","gross":"6.5880000000000000"}}],
         "locations":[{"name":"nbg1","available":true},{"name":"hel1","available":false}]},
        {"name":"cx22","cores":2,"memory":4.0,"disk":40,"cpu_type":"shared",
         "architecture":"x86","deprecation":{"announced":"2025-10-01T00:00:00Z"},
         "prices":[{"location":"nbg1","price_monthly":{"net":"3.7900000000","gross":"4.5101000000000000"}}]}
      ],"meta":{"pagination":{"page":1,"next_page":2}}}
      """;

  static final String PAGE_2 =
      """
      {"server_types":[
        {"name":"cx33","cores":4,"memory":8.0,"disk":80,"cpu_type":"shared",
         "architecture":"x86","deprecation":null,
         "prices":[{"location":"nbg1","price_monthly":{"net":"8.4900000000","gross":"10.1880000000000000"}}]},
        {"name":"cx43","cores":8,"memory":16.0,"disk":160,"cpu_type":"shared",
         "architecture":"x86","deprecation":null,
         "prices":[{"location":"hel1","price_monthly":{"net":"15.9900000000","gross":"19.1880000000000000"}}]}
      ],"meta":{"pagination":{"page":2,"next_page":null}}}
      """;

  static final String PRICING =
      """
      {"pricing":{"currency":"EUR","primary_ips":[
        {"type":"ipv6","prices":[{"location":"nbg1","price_monthly":{"net":"0","gross":"0"}}]},
        {"type":"ipv4","prices":[
          {"location":"nbg1","price_monthly":{"net":"0.5000000000","gross":"0.6000000000000000"}},
          {"location":"hel1","price_monthly":{"net":"0.5000000000","gross":"0.6000000000000000"}}]}]}}
      """;

  // Two samples a minute apart; the disk read series misses the second, as Hetzner sends gaps.
  static final String METRICS =
      """
      {"metrics":{"start":"2026-11-14T10:00:00Z","end":"2026-11-14T10:01:00Z","step":60,
       "time_series":{
         "cpu":{"values":[[1794650400.123,"150"],[1794650460,"NaN"]]},
         "disk.0.bandwidth.read":{"values":[[1794650400,"4096"]]},
         "network.0.pps.in":{"values":[[1794650400,"1.5"],[1794650460,"2"]]}}}}
      """;

  private static final JsonMapper JSON = JsonMapper.builder().build();

  private final HttpServer server;
  public final List<String> authorizations = new CopyOnWriteArrayList<>();
  public final AtomicInteger requests = new AtomicInteger();
  public final List<JsonNode> createBodies = new CopyOnWriteArrayList<>();
  public final Map<Long, ObjectNode> servers = new ConcurrentHashMap<>();
  public final Map<Long, ObjectNode> firewalls = new ConcurrentHashMap<>();
  public final Map<Long, ObjectNode> images = new ConcurrentHashMap<>();
  public final Map<String, ObjectNode> sshKeys = new ConcurrentHashMap<>();
  public final List<String> metricsQueries = new CopyOnWriteArrayList<>();
  public volatile int status = 200;
  private final AtomicLong ids = new AtomicLong(5000);

  public FakeHetzner() {
    try {
      server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    server.createContext(
        "/server_types",
        exchange -> {
          recordRequest(exchange);
          var page = exchange.getRequestURI().getQuery().contains("page=2") ? PAGE_2 : PAGE_1;
          answer(exchange, 200, page);
        });
    server.createContext(
        "/pricing",
        exchange -> {
          recordRequest(exchange);
          answer(exchange, 200, PRICING);
        });
    server.createContext("/servers", this::servers);
    server.createContext("/firewalls", this::firewalls);
    server.createContext("/images", this::images);
    server.createContext("/ssh_keys", this::sshKeys);
    server.start();
  }

  private void servers(HttpExchange exchange) throws IOException {
    recordRequest(exchange);
    var path = exchange.getRequestURI().getPath();
    if (path.endsWith("/metrics")) {
      metricsQueries.add(
          URLDecoder.decode(exchange.getRequestURI().getRawQuery(), StandardCharsets.UTF_8));
      answer(exchange, 200, METRICS);
      return;
    }
    // POST /servers/{id}/actions/shutdown or /poweron sets its status as Hetzner would once done.
    var action = path.split("/");
    if (action.length == 5 && "actions".equals(action[3])) {
      var machine = servers.get(Long.parseLong(action[2]));
      if (machine == null) {
        answer(exchange, 404, "{}");
        return;
      }
      machine.put("status", "shutdown".equals(action[4]) ? "off" : "running");
      answer(exchange, 201, "{\"action\":{}}");
      return;
    }
    switch (exchange.getRequestMethod()) {
      case "GET" -> {
        var list = JSON.createArrayNode();
        servers.values().stream().filter(s -> matches(exchange, s)).forEach(list::add);
        var body = JSON.createObjectNode();
        body.set("servers", list);
        body.putObject("meta").putObject("pagination").putNull("next_page");
        answer(exchange, 200, body.toString());
      }
      case "POST" -> {
        var request = JSON.readTree(exchange.getRequestBody());
        createBodies.add(request);
        var id = ids.incrementAndGet();
        var created = JSON.createObjectNode();
        created.put("id", id);
        created.put("name", request.path("name").asString());
        created.put("created", "2026-11-14T10:00:00Z");
        created.put("status", "initializing");
        created.putObject("server_type").put("name", request.path("server_type").asString());
        var net = created.putObject("public_net");
        net.putObject("ipv4").put("ip", "203.0.113." + (id % 250));
        net.putObject("ipv6").put("ip", "2001:db8:0:" + Long.toHexString(id) + "::/64");
        created.set("labels", request.path("labels"));
        servers.put(id, created);
        var body = JSON.createObjectNode();
        body.set("server", created);
        body.put("root_password", "never-read");
        answer(exchange, 201, body.toString());
      }
      case "DELETE" -> {
        var id = Long.parseLong(path.substring(path.lastIndexOf('/') + 1));
        answer(exchange, servers.remove(id) == null ? 404 : 200, "{\"action\":{}}");
      }
      default -> answer(exchange, 405, "{}");
    }
  }

  private void firewalls(HttpExchange exchange) throws IOException {
    recordRequest(exchange);
    var path = exchange.getRequestURI().getPath();
    if (path.endsWith("/actions/set_rules")) {
      var id = Long.parseLong(path.split("/")[2]);
      var firewall = firewalls.get(id);
      if (firewall == null) {
        answer(exchange, 404, "{}");
        return;
      }
      firewall.set("rules", JSON.readTree(exchange.getRequestBody()).path("rules"));
      answer(exchange, 201, "{\"actions\":[]}");
      return;
    }
    switch (exchange.getRequestMethod()) {
      case "GET" -> {
        var list = JSON.createArrayNode();
        firewalls.values().stream().filter(f -> matches(exchange, f)).forEach(list::add);
        var body = JSON.createObjectNode();
        body.set("firewalls", list);
        body.putObject("meta").putObject("pagination").putNull("next_page");
        answer(exchange, 200, body.toString());
      }
      case "POST" -> {
        var request = JSON.readTree(exchange.getRequestBody());
        var created = JSON.createObjectNode();
        var id = ids.incrementAndGet();
        created.put("id", id);
        created.put("name", request.path("name").asString());
        created.put("created", "2026-11-14T10:00:00Z");
        created.set("labels", request.path("labels"));
        created.set("rules", request.path("rules"));
        created.putArray("applied_to");
        firewalls.put(id, created);
        var body = JSON.createObjectNode();
        body.set("firewall", created);
        answer(exchange, 201, body.toString());
      }
      case "DELETE" -> {
        var id = Long.parseLong(path.substring(path.lastIndexOf('/') + 1));
        answer(exchange, firewalls.remove(id) == null ? 404 : 204, "");
      }
      default -> answer(exchange, 405, "{}");
    }
  }

  // GET by ?name=, and POST, which Hetzner refuses with 409 for a name already taken.
  private void sshKeys(HttpExchange exchange) throws IOException {
    recordRequest(exchange);
    if ("POST".equals(exchange.getRequestMethod())) {
      var request = JSON.readTree(exchange.getRequestBody());
      var name = request.path("name").asString();
      if (sshKeys.containsKey(name)) {
        answer(exchange, 409, "{}");
        return;
      }
      var key = JSON.createObjectNode();
      key.put("id", ids.incrementAndGet());
      key.put("name", name);
      key.put("public_key", request.path("public_key").asString());
      sshKeys.put(name, key);
      var body = JSON.createObjectNode();
      body.set("ssh_key", key);
      answer(exchange, 201, body.toString());
      return;
    }
    var name =
        lastValue(
            URLDecoder.decode(exchange.getRequestURI().getRawQuery(), StandardCharsets.UTF_8),
            "name");
    var list = JSON.createArrayNode();
    if (sshKeys.containsKey(name)) {
      list.add(sshKeys.get(name));
    }
    var body = JSON.createObjectNode();
    body.set("ssh_keys", list);
    answer(exchange, 200, body.toString());
  }

  /** A snapshot labelled {@code image=<image>}, as the image build leaves it. */
  public void snapshot(long id, String image, String created) {
    var snapshot = JSON.createObjectNode();
    snapshot.put("id", id);
    snapshot.put("type", "snapshot");
    snapshot.put("created", created);
    snapshot.putObject("labels").put("image", image);
    images.put(id, snapshot);
  }

  // Newest first, honouring per_page, as the client asks for.
  private void images(HttpExchange exchange) throws IOException {
    recordRequest(exchange);
    var query = URLDecoder.decode(exchange.getRequestURI().getRawQuery(), StandardCharsets.UTF_8);
    var perPage = Integer.parseInt(lastValue(query, "per_page"));
    var list = JSON.createArrayNode();
    images.values().stream()
        .filter(i -> matches(exchange, i))
        .sorted((a, b) -> b.path("created").asString().compareTo(a.path("created").asString()))
        .limit(perPage)
        .forEach(list::add);
    var body = JSON.createObjectNode();
    body.set("images", list);
    answer(exchange, 200, body.toString());
  }

  // The label_selector query parameter: comma-joined key=value pairs, all of which must match.
  private static boolean matches(HttpExchange exchange, JsonNode resource) {
    var query = URLDecoder.decode(exchange.getRequestURI().getRawQuery(), StandardCharsets.UTF_8);
    var selector = lastValue(query, "label_selector");
    for (var term : selector.split(",")) {
      var kv = term.split("=", 2);
      if (!kv[1].equals(resource.path("labels").path(kv[0]).asString())) {
        return false;
      }
    }
    return true;
  }

  private void recordRequest(HttpExchange exchange) {
    requests.incrementAndGet();
    authorizations.add(exchange.getRequestHeaders().getFirst("Authorization"));
  }

  private void answer(HttpExchange exchange, int code, String body) throws IOException {
    var effective = status == 200 ? code : status;
    var bytes = (status == 200 ? body : "{\"error\":{}}").getBytes(StandardCharsets.UTF_8);
    // HttpServer takes -1 as "no body", which is what a 204 must be.
    exchange.sendResponseHeaders(effective, bytes.length == 0 ? -1 : bytes.length);
    exchange.getResponseBody().write(bytes);
    exchange.close();
  }

  public URI url() {
    return URI.create("http://localhost:" + server.getAddress().getPort());
  }

  @Override
  public void close() {
    server.stop(0);
  }
}
