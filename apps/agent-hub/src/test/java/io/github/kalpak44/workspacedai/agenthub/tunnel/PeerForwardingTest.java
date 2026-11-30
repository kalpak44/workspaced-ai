package io.github.kalpak44.workspacedai.agenthub.tunnel;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpServer;
import io.github.kalpak44.workspacedai.agenthub.TestCallers;
import io.github.kalpak44.workspacedai.agenthub.TestDatabase;
import io.github.kalpak44.workspacedai.agenthub.WorkspacedAiAgentHubApplication;
import io.github.kalpak44.workspacedai.agenthub.agent.EnrollmentService;
import io.github.kalpak44.workspacedai.agenthub.agent.TestAgent;
import io.github.kalpak44.workspacedai.agenthub.agent.web.InternalRoutesFilter;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.jdbc.autoconfigure.JdbcConnectionDetails;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;

/**
 * Two instances on one database, as in the cluster: the API calls this one while the VM's worker is
 * connected to the other, so every call has to be carried through the peer.
 */
@SpringBootTest(
    webEnvironment = WebEnvironment.RANDOM_PORT,
    properties = "workspaced.agent-hub.worker-wait=2s")
@Import({TestDatabase.class, TestCallers.class, PeerForwardingTest.Directory.class})
class PeerForwardingTest {

  private static final byte TEXT = 0x01;
  // The peers this instance sees; the test points them at the second instance.
  private static final List<URI> PEERS = new CopyOnWriteArrayList<>();
  private static final AtomicInteger PEER_LOOKUPS = new AtomicInteger();
  private static ConfigurableApplicationContext peer;

  @LocalServerPort int port;
  @Autowired EnrollmentService enrollments;
  @Autowired WorkerRegistry registry;
  @Autowired JdbcConnectionDetails database;

  private final HttpClient http = HttpClient.newHttpClient();

  @BeforeEach
  void startThePeer() {
    if (peer == null) {
      peer =
          new SpringApplicationBuilder(WorkspacedAiAgentHubApplication.class, TestCallers.class)
              // Arguments, which outrank the test config file that would run the schema again.
              .run(
                  "--server.port=0",
                  "--spring.datasource.url=" + database.getJdbcUrl(),
                  "--spring.datasource.username=" + database.getUsername(),
                  "--spring.datasource.password=" + database.getPassword(),
                  // The first instance has made the tables already.
                  "--spring.sql.init.mode=never",
                  "--workspaced.agent-hub.worker-wait=2s");
      PEERS.add(URI.create("http://localhost:" + peerPort() + "/api/v1"));
    }
  }

  @AfterAll
  static void stopThePeer() {
    if (peer != null) {
      peer.close();
      peer = null;
    }
    PEERS.clear();
  }

  @Test
  void carriesAnHttpCallThroughThePeerHoldingTheWorker() throws Exception {
    var vm = UUID.randomUUID();
    var worker = peerWorker(vm, enrolled(vm));

    var answer =
        http.sendAsync(
            api(harness(vm, "/api/session?x=1"))
                .header("Content-Type", "application/json")
                .POST(BodyPublishers.ofString("{\"title\":\"hi\"}"))
                .build(),
            BodyHandlers.ofString());

    var head = worker.nextJson();
    assertThat(head.path("method").asString()).isEqualTo("POST");
    assertThat(head.path("path").asString()).isEqualTo("/api/session?x=1");
    assertThat(head.path("headers").propertyNames())
        .noneMatch(name -> name.equalsIgnoreCase(Peers.FORWARDED))
        .noneMatch(name -> name.equalsIgnoreCase(InternalRoutesFilter.TOKEN_HEADER));
    assertThat(new String(worker.nextBytes(), StandardCharsets.UTF_8))
        .isEqualTo("{\"title\":\"hi\"}");
    assertThat(worker.nextJson().path("type").asString()).isEqualTo("end");
    worker.send("{\"type\":\"response\",\"status\":201,\"headers\":{\"X-Harness\":[\"a\",\"b\"]}}");
    worker.send("{\"id\":\"ses_1\"}".getBytes(StandardCharsets.UTF_8));
    worker.send("{\"type\":\"end\"}");

    var response = answer.get(10, TimeUnit.SECONDS);
    assertThat(response.statusCode()).isEqualTo(201);
    assertThat(response.body()).isEqualTo("{\"id\":\"ses_1\"}");
    assertThat(response.headers().allValues("X-Harness")).containsExactly("a", "b");
    assertThat(registry.idle(vm)).isZero();
  }

  @Test
  void relaysASocketThroughThePeerBothWays() throws Exception {
    var vm = UUID.randomUUID();
    var worker = peerWorker(vm, enrolled(vm));

    var opening =
        TestSocket.connect(
            http,
            uri("ws", "/internal/vms/" + vm + "/harness/api/pty/pty_1/connect"),
            Map.of(InternalRoutesFilter.TOKEN_HEADER, TestCallers.API),
            "opencode",
            "other");
    var head = worker.nextJson();
    assertThat(head.path("type").asString()).isEqualTo("ws");
    assertThat(head.path("path").asString()).isEqualTo("/api/pty/pty_1/connect");
    worker.send("{\"type\":\"open\",\"protocol\":\"opencode\"}");
    worker.relay("welcome");

    var api = opening.get(10, TimeUnit.SECONDS);
    assertThat(api.socket.getSubprotocol()).isEqualTo("opencode");
    assertThat(api.next()).isEqualTo("welcome");
    api.socket.sendText("ls\r", true).join();
    assertThat(worker.nextBytes()).isEqualTo(new byte[] {TEXT, 'l', 's', '\r'});

    api.socket.sendClose(1000, "done").join();
    var end = worker.nextJson();
    assertThat(end.path("type").asString()).isEqualTo("end");
    assertThat(end.path("code").asInt()).isEqualTo(1000);
  }

  @Test
  void closesTheApisSocketWhenTheHarnessEndsItOnThePeer() throws Exception {
    var vm = UUID.randomUUID();
    var worker = peerWorker(vm, enrolled(vm));
    var opening =
        TestSocket.connect(
            http,
            uri("ws", "/internal/vms/" + vm + "/harness/api/pty/pty_2/connect"),
            Map.of(InternalRoutesFilter.TOKEN_HEADER, TestCallers.API));
    worker.nextJson();
    worker.send("{\"type\":\"open\",\"protocol\":\"\"}");
    var api = opening.get(10, TimeUnit.SECONDS);

    worker.send("{\"type\":\"end\",\"code\":4000,\"reason\":\"exited\"}");

    assertThat(api.nextClose()).isEqualTo(new TestSocket.Closed(4000, "exited"));
  }

  @Test
  void findsAWorkerThatConnectsToThePeerWhileTheCallWaits() throws Exception {
    var vm = UUID.randomUUID();
    var agent = enrolled(vm);
    var lookups = PEER_LOOKUPS.get();
    var answer =
        http.sendAsync(api(harness(vm, "/api/info")).GET().build(), BodyHandlers.ofString());
    Awaitility.await().atMost(Duration.ofSeconds(5)).until(() -> PEER_LOOKUPS.get() > lookups);

    var worker = peerWorker(vm, agent);
    worker.nextJson();
    worker.nextJson();
    worker.send("{\"type\":\"response\",\"status\":200,\"headers\":{}}");
    worker.send("{\"type\":\"end\"}");

    assertThat(answer.get(10, TimeUnit.SECONDS).statusCode()).isEqualTo(200);
  }

  @Test
  void looksAgainWhenAPeerTurnsOutToHaveNoWorker() throws Exception {
    var vm = UUID.randomUUID();
    var agent = enrolled(vm);
    // Claims one idle worker once, then has none when the call arrives, as after a race.
    var asked = new AtomicInteger();
    var liar = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
    liar.createContext(
        "/",
        exchange -> {
          var workers = exchange.getRequestURI().getPath().endsWith("/workers");
          var body =
              (workers ? "{\"idle\":" + (asked.getAndIncrement() == 0 ? 1 : 0) + "}" : "{}")
                  .getBytes(StandardCharsets.UTF_8);
          if (!workers) {
            exchange.getResponseHeaders().add(TunnelException.NO_WORKER, "1");
          }
          exchange.sendResponseHeaders(workers ? 200 : 503, body.length);
          exchange.getResponseBody().write(body);
          exchange.close();
        });
    liar.start();
    var real = List.copyOf(PEERS);
    PEERS.addFirst(URI.create("http://localhost:" + liar.getAddress().getPort() + "/api/v1"));
    try {
      var answer =
          http.sendAsync(api(harness(vm, "/api/info")).GET().build(), BodyHandlers.ofString());
      Awaitility.await().atMost(Duration.ofSeconds(5)).until(() -> asked.get() > 1);

      var worker = peerWorker(vm, agent);
      worker.nextJson();
      worker.nextJson();
      worker.send("{\"type\":\"response\",\"status\":200,\"headers\":{}}");
      worker.send("{\"type\":\"end\"}");

      assertThat(answer.get(10, TimeUnit.SECONDS).statusCode()).isEqualTo(200);
    } finally {
      liar.stop(0);
      PEERS.clear();
      PEERS.addAll(real);
    }
  }

  @Test
  void answersACarriedCallItCannotServeQuicklyAndSaysWhy() throws Exception {
    var vm = UUID.randomUUID();
    enrolled(vm);
    var started = System.nanoTime();

    var response =
        http.send(
            api(harness(vm, "/api/info")).header(Peers.FORWARDED, "1").GET().build(),
            BodyHandlers.ofString());

    assertThat(response.statusCode()).isEqualTo(503);
    assertThat(response.headers().firstValue(TunnelException.NO_WORKER)).isPresent();
    assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(2));
  }

  @Test
  void answersUnavailableWhenNoInstanceHasAWorker() throws Exception {
    var vm = UUID.randomUUID();
    enrolled(vm);

    var response = http.send(api(harness(vm, "/api/info")).GET().build(), BodyHandlers.ofString());

    assertThat(response.statusCode()).isEqualTo(503);
  }

  @Test
  void servesACarriedCallFromItsOwnWorkersAlone() throws Exception {
    var vm = UUID.randomUUID();
    peerWorker(vm, enrolled(vm));

    var response =
        http.send(
            api(harness(vm, "/api/info")).header(Peers.FORWARDED, "1").GET().build(),
            BodyHandlers.ofString());

    assertThat(response.statusCode()).isEqualTo(503);
  }

  @Test
  void tellsAPeerHowManyOfAVmsWorkersAreIdle() throws Exception {
    var vm = UUID.randomUUID();
    var agent = enrolled(vm);
    peerWorker(vm, agent);
    peerWorker(vm, agent);
    var workers = URI.create("http://localhost:" + peerPort() + "/api/v1/internal/vms/");

    var answer =
        http.send(api(workers.resolve(vm + "/workers")).GET().build(), BodyHandlers.ofString());
    var unproven =
        http.send(
            HttpRequest.newBuilder(workers.resolve(vm + "/workers")).build(),
            BodyHandlers.ofString());

    assertThat(answer.body()).isEqualTo("{\"idle\":2}");
    assertThat(unproven.statusCode()).isEqualTo(401);
  }

  private TestAgent enrolled(UUID vm) {
    var agent = new TestAgent();
    enrollments.enroll(vm, enrollments.issue(vm).token(), agent.publicKey());
    return agent;
  }

  /** A worker the peer has registered, so a call made next finds it there and not here. */
  private TestSocket peerWorker(UUID vm, TestAgent agent) throws Exception {
    var workers = peer.getBean(WorkerRegistry.class);
    var before = workers.idle(vm);
    var timestamp = Instant.now().getEpochSecond();
    var headers = new HashMap<String, String>();
    headers.put("X-Agent-Vm", vm.toString());
    headers.put("X-Agent-Timestamp", Long.toString(timestamp));
    headers.put(
        "X-Agent-Signature-V2", agent.sign("GET", "/api/v1/agent/tunnel", timestamp, new byte[0]));
    var worker =
        TestSocket.connect(
                http, URI.create("ws://localhost:" + peerPort() + "/api/v1/agent/tunnel"), headers)
            .get(5, TimeUnit.SECONDS);
    Awaitility.await().atMost(Duration.ofSeconds(5)).until(() -> workers.idle(vm) == before + 1);
    return worker;
  }

  private static int peerPort() {
    return ((WebServerApplicationContext) peer).getWebServer().getPort();
  }

  private static HttpRequest.Builder api(URI uri) {
    return HttpRequest.newBuilder(uri).header(InternalRoutesFilter.TOKEN_HEADER, TestCallers.API);
  }

  private URI harness(UUID vm, String path) {
    return uri("http", "/internal/vms/" + vm + "/harness" + path);
  }

  private URI uri(String scheme, String path) {
    return URI.create(scheme + "://localhost:" + port + "/api/v1" + path);
  }

  @TestConfiguration(proxyBeanMethods = false)
  static class Directory {

    @Bean
    @Primary
    PeerDirectory testPeerDirectory() {
      return () -> {
        PEER_LOOKUPS.incrementAndGet();
        return List.copyOf(PEERS);
      };
    }
  }
}
