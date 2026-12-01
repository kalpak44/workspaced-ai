package io.github.kalpak44.workspacedai.agenthub.tunnel;

import static org.assertj.core.api.Assertions.*;

import io.github.kalpak44.workspacedai.agenthub.TestCallers;
import io.github.kalpak44.workspacedai.agenthub.TestDatabase;
import io.github.kalpak44.workspacedai.agenthub.WorkspacedAiAgentHubApplication;
import io.github.kalpak44.workspacedai.agenthub.agent.EnrollmentService;
import io.github.kalpak44.workspacedai.agenthub.agent.TestAgent;
import io.github.kalpak44.workspacedai.agenthub.agent.web.InternalRoutesFilter;
import io.github.kalpak44.workspacedai.agenthub.control.ControlSocketHandler;
import io.github.kalpak44.workspacedai.agenthub.control.EnvelopeCodec;
import io.github.kalpak44.workspacedai.agenthub.control.FrameCodec;
import io.github.kalpak44.workspacedai.agenthub.control.FrameCodec.Frame;
import io.github.kalpak44.workspacedai.agenthub.streams.HarnessStream;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse.BodyHandlers;
import java.net.http.WebSocketHandshakeException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.jdbc.autoconfigure.JdbcConnectionDetails;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {
      "workspaced.features.control-v1=true",
      "workspaced.features.streams-v1=true",
      "workspaced.agent-hub.control.pod=ingress",
      "workspaced.agent-hub.worker-wait=1s"
    })
@Import({TestDatabase.class, TestCallers.class})
class StreamsRoutesTest {
  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final int PEER_PORT = availablePort();
  private static ConfigurableApplicationContext peer;
  @LocalServerPort int port;
  @Autowired EnrollmentService enrollments;
  @Autowired ControlSocketHandler control;
  @Autowired MeterRegistry meters;
  @Autowired JdbcConnectionDetails database;
  private final HttpClient http = HttpClient.newHttpClient();

  @DynamicPropertySource
  static void properties(DynamicPropertyRegistry registry) {
    registry.add("workspaced.agent-hub.peers.port", () -> PEER_PORT);
  }

  private static int availablePort() {
    try (var socket = new ServerSocket(0)) {
      return socket.getLocalPort();
    } catch (IOException e) {
      throw new IllegalStateException(e);
    }
  }

  @AfterAll
  static void stopPeer() {
    if (peer != null) peer.close();
  }

  @Test
  void streamsUploadAndResponseWithoutPerCallNonceOrTouchWrites() throws Exception {
    try (var vm = connect(port, true)) {
      double nonces = counter("agent.hub.nonce.claims");
      double touches = counter("agent.hub.touch.writes");
      var body = new byte[700000];
      Arrays.fill(body, (byte) 'u');
      var answer =
          http.sendAsync(
              api(vm.id, "/api/session?x=1")
                  .header("Content-Type", "application/octet-stream")
                  .header("Authorization", "private")
                  .POST(BodyPublishers.ofByteArray(body))
                  .build(),
              BodyHandlers.ofInputStream());
      var open = vm.next();
      assertThat(open.type()).isEqualTo(1);
      var head = JSON.readTree(open.payload());
      assertThat(head.path("kind").asString()).isEqualTo("http");
      assertThat(head.path("method").asString()).isEqualTo("POST");
      assertThat(head.path("path").asString()).isEqualTo("/api/session?x=1");
      assertThat(head.path("headers").propertyNames())
          .noneMatch(name -> name.equalsIgnoreCase("Authorization"))
          .noneMatch(name -> name.equalsIgnoreCase(InternalRoutesFilter.TOKEN_HEADER));
      vm.response(open.stream(), 201);
      vm.data(open.stream(), "first".getBytes(StandardCharsets.UTF_8));
      var response = answer.get(5, TimeUnit.SECONDS);
      assertThat(response.statusCode()).isEqualTo(201);
      assertThat(response.headers().allValues("X-Test")).containsExactly("a", "b");
      assertThat(new String(response.body().readNBytes(5), StandardCharsets.UTF_8))
          .isEqualTo("first");
      var upload = new ByteArrayOutputStream();
      while (true) {
        var frame = vm.next();
        if (frame.type() == 3) break;
        if (frame.type() == 2) {
          upload.writeBytes(frame.payload());
          vm.window(open.stream(), frame.payload().length);
        }
      }
      assertThat(upload.toByteArray()).isEqualTo(body);
      vm.data(open.stream(), "second".getBytes(StandardCharsets.UTF_8));
      vm.close(open.stream(), 0);
      try (var responseBody = response.body()) {
        assertThat(new String(responseBody.readAllBytes(), StandardCharsets.UTF_8))
            .isEqualTo("second");
      }
      assertThat(counter("agent.hub.nonce.claims")).isEqualTo(nonces);
      assertThat(counter("agent.hub.touch.writes")).isEqualTo(touches);
      Awaitility.await()
          .atMost(Duration.ofSeconds(3))
          .until(() -> control.streams(vm.id).active() == 0);
    }
  }

  @Test
  void relaysWebSocketMessagesAndCloseWithFragmentedUtf8AndLargeBinary() throws Exception {
    try (var vm = connect(port, true)) {
      var opening = socket(vm.id, "terminal", "other");
      var open = vm.next();
      assertThat(JSON.readTree(open.payload()).path("kind").asString()).isEqualTo("ws");
      vm.socketResponse(open.stream(), "terminal");
      var api = opening.get(5, TimeUnit.SECONDS);
      assertThat(api.socket.getSubprotocol()).isEqualTo("terminal");
      vm.data(open.stream(), new byte[] {1, 0, (byte) 0xcf});
      vm.data(open.stream(), new byte[] {1, 1, (byte) 0x80});
      assertThat(api.next()).isEqualTo("π");
      api.socket.sendText("ls\r", true).join();
      var text = vm.nextData();
      assertThat(text.payload()).containsExactly(1, 1, 'l', 's', '\r');
      var binary = new byte[600000];
      Arrays.fill(binary, (byte) 7);
      api.socket.sendBinary(ByteBuffer.wrap(binary), true).join();
      var received = new ByteArrayOutputStream();
      while (received.size() < binary.length) {
        var frame = vm.nextData();
        assertThat(frame.payload()[0]).isEqualTo((byte) 2);
        received.write(frame.payload(), 2, frame.payload().length - 2);
        vm.window(open.stream(), frame.payload().length);
      }
      assertThat(received.toByteArray()).isEqualTo(binary);
      for (int offset = 0; offset < binary.length; offset += HarnessStream.CHUNK - 2) {
        int length = Math.min(HarnessStream.CHUNK - 2, binary.length - offset);
        var fragment =
            ByteBuffer.allocate(length + 2)
                .put((byte) 2)
                .put((byte) (offset + length == binary.length ? 1 : 0))
                .put(binary, offset, length)
                .array();
        vm.data(open.stream(), fragment);
        assertThat(ByteBuffer.wrap(vm.until(4).payload()).getInt()).isEqualTo(fragment.length);
      }
      assertThat((byte[]) api.next()).isEqualTo(binary);
      vm.send(3, open.stream(), Map.of("code", 4000, "reason", "exited"));
      assertThat(api.nextClose()).isEqualTo(new TestSocket.Closed(4000, "exited"));
    }
  }

  @Test
  void malformedWebSocketFragmentsFailOnlyTheirStream() throws Exception {
    try (var vm = connect(port, true)) {
      for (var payload : List.of(new byte[0], new byte[] {3, 1}, new byte[] {1, 2})) {
        var opening = socket(vm.id);
        var open = vm.until(1);
        vm.socketResponse(open.stream(), "");
        var api = opening.get(5, TimeUnit.SECONDS);
        vm.data(open.stream(), payload);
        assertThat(JSON.readTree(vm.until(3).payload()).path("code").asInt()).isEqualTo(3);
        assertThat(api.nextClose().code()).isEqualTo(1002);
      }
      var opening = socket(vm.id);
      var open = vm.until(1);
      vm.socketResponse(open.stream(), "");
      var api = opening.get(5, TimeUnit.SECONDS);
      vm.data(open.stream(), new byte[] {1, 1, (byte) 0xff});
      assertThat(JSON.readTree(vm.until(3).payload()).path("code").asInt()).isEqualTo(3);
      assertThat(api.nextClose().code()).isEqualTo(1007);
      assertThat(control.streams(vm.id)).isNotNull();
    }
  }

  @Test
  void callerCancellationSendsCleanCloseAndReleasesStream() throws Exception {
    try (var vm = connect(port, true)) {
      var opening = socket(vm.id);
      var open = vm.next();
      vm.socketResponse(open.stream(), "");
      var api = opening.get(5, TimeUnit.SECONDS);
      api.socket.sendClose(1000, "private request contents").join();
      var close = vm.next();
      assertThat(close.type()).isEqualTo(3);
      assertThat(JSON.readTree(close.payload()).path("code").asInt()).isEqualTo(1000);
      assertThat(JSON.readTree(close.payload()).path("reason").asString()).isEmpty();
      Awaitility.await()
          .atMost(Duration.ofSeconds(3))
          .until(() -> control.streams(vm.id).active() == 0);
    }
  }

  @Test
  void upstreamFailureAndUnofferedProtocolRefuseUpgrade() throws Exception {
    try (var vm = connect(port, true)) {
      var opening = socket(vm.id);
      var open = vm.next();
      vm.send(3, open.stream(), Map.of("code", 2, "reason", "private", "status", 503));
      assertThatThrownBy(() -> opening.get(5, TimeUnit.SECONDS))
          .hasCauseInstanceOf(WebSocketHandshakeException.class)
          .satisfies(
              e ->
                  assertThat(
                          ((WebSocketHandshakeException) e.getCause()).getResponse().statusCode())
                      .isEqualTo(503));
      var invalid = socket(vm.id, "offered");
      var next = vm.next();
      vm.socketResponse(next.stream(), "unoffered");
      assertThatThrownBy(() -> invalid.get(5, TimeUnit.SECONDS))
          .hasCauseInstanceOf(WebSocketHandshakeException.class);
      assertThat(JSON.readTree(vm.next().payload()).path("code").asInt()).isEqualTo(3);
    }
  }

  @Test
  void retainsLegacyWorkerForVmWithoutNegotiatedCapability() throws Exception {
    try (var vm = connect(port, false)) {
      var worker =
          TestSocket.connect(http, uri("ws", port, "/agent/tunnel"), vm.headers("/agent/tunnel"))
              .get(5, TimeUnit.SECONDS);
      var answer = http.sendAsync(api(vm.id, "/api/info").GET().build(), BodyHandlers.ofString());
      assertThat(worker.nextJson().path("type").asString()).isEqualTo("http");
      worker.nextJson();
      worker.send("{\"type\":\"response\",\"status\":200,\"headers\":{}}");
      worker.send("legacy".getBytes(StandardCharsets.UTF_8));
      worker.send("{\"type\":\"end\"}");
      assertThat(answer.get(5, TimeUnit.SECONDS).body()).isEqualTo("legacy");
    }
  }

  @Test
  void routesHttpAndWebSocketStraightToRegistryOwnerAndGuardsForwardingLoops() throws Exception {
    startPeer();
    try (var vm = connect(PEER_PORT, true)) {
      var answer =
          http.sendAsync(api(vm.id, "/api/info?q=1").GET().build(), BodyHandlers.ofString());
      var open = vm.next();
      assertThat(JSON.readTree(open.payload()).path("path").asString()).isEqualTo("/api/info?q=1");
      assertThat(JSON.readTree(open.payload()).path("headers").propertyNames())
          .noneMatch(name -> name.equalsIgnoreCase(Peers.FORWARDED));
      vm.next(); // Empty request half-close.
      vm.response(open.stream(), 202);
      vm.data(open.stream(), new byte[] {'o', 'k'});
      vm.close(open.stream(), 0);
      assertThat(answer.get(5, TimeUnit.SECONDS).body()).isEqualTo("ok");
      var opening = socket(vm.id, "terminal");
      var ws = vm.until(1);
      vm.socketResponse(ws.stream(), "terminal");
      var api = opening.get(5, TimeUnit.SECONDS);
      vm.data(ws.stream(), new byte[] {1, 1, 'h', 'i'});
      assertThat(api.next()).isEqualTo("hi");
      api.socket.sendText("x", true).join();
      assertThat(vm.nextData().payload()).containsExactly(1, 1, 'x');
      api.socket.sendClose(1000, "").join();
      vm.until(3);
      var loop =
          http.send(
              api(vm.id, "/api/info").header(Peers.FORWARDED, "1").GET().build(),
              BodyHandlers.ofString());
      assertThat(loop.statusCode()).isEqualTo(503);
    }
  }

  private synchronized void startPeer() {
    if (peer == null) {
      peer =
          new SpringApplicationBuilder(WorkspacedAiAgentHubApplication.class, TestCallers.class)
              .run(
                  "--server.port=" + PEER_PORT,
                  "--spring.datasource.url=" + database.getJdbcUrl(),
                  "--spring.datasource.username=" + database.getUsername(),
                  "--spring.datasource.password=" + database.getPassword(),
                  "--spring.sql.init.mode=never",
                  "--workspaced.features.control-v1=true",
                  "--workspaced.features.streams-v1=true",
                  "--workspaced.agent-hub.control.pod=127.0.0.1");
    }
  }

  private double counter(String name) {
    var counter = meters.find(name).counter();
    return counter == null ? 0 : counter.count();
  }

  private ControlVm connect(int targetPort, boolean streams) throws Exception {
    var vm = new ControlVm();
    enrollments.enroll(vm.id, enrollments.issue(vm.id).token(), vm.agent.publicKey());
    vm.socket =
        TestSocket.connect(
                http, uri("ws", targetPort, "/agent/connect"), vm.headers("/agent/connect"))
            .get(5, TimeUnit.SECONDS);
    vm.socket
        .socket
        .sendBinary(
            new EnvelopeCodec()
                .encode(
                    "hello",
                    null,
                    Map.of(
                        "supervisorVersion",
                        "test",
                        "capabilities",
                        streams ? List.of("control.v1", "streams.v1") : List.of("control.v1"),
                        "observedRevision",
                        0,
                        "bootId",
                        UUID.randomUUID().toString()),
                    Instant.now()),
            true)
        .join();
    var welcome = JSON.readTree(vm.next().payload());
    assertThat(welcome.path("type").asString()).isEqualTo("welcome");
    assertThat(welcome.path("payload").path("features").toString().contains("streams.v1"))
        .isEqualTo(streams);
    return vm;
  }

  private HttpRequest.Builder api(UUID vm, String path) {
    return HttpRequest.newBuilder(uri("http", port, "/internal/vms/" + vm + "/harness" + path))
        .timeout(Duration.ofSeconds(10))
        .header(InternalRoutesFilter.TOKEN_HEADER, TestCallers.API);
  }

  private CompletableFuture<TestSocket> socket(UUID vm, String... protocols) {
    return TestSocket.connect(
        http,
        uri("ws", port, "/internal/vms/" + vm + "/harness/pty"),
        Map.of(InternalRoutesFilter.TOKEN_HEADER, TestCallers.API),
        protocols);
  }

  private static URI uri(String scheme, int targetPort, String path) {
    return URI.create(scheme + "://localhost:" + targetPort + "/api/v1" + path);
  }

  private final class ControlVm implements AutoCloseable {
    final UUID id = UUID.randomUUID();
    final TestAgent agent = new TestAgent();
    TestSocket socket;

    Map<String, String> headers(String path) {
      long now = Instant.now().getEpochSecond();
      return Map.of(
          "X-Agent-Vm",
          id.toString(),
          "X-Agent-Timestamp",
          Long.toString(now),
          "X-Agent-Signature-V2",
          agent.sign("GET", "/api/v1" + path, now, new byte[0]));
    }

    Frame next() throws Exception {
      return FrameCodec.decode(ByteBuffer.wrap(socket.nextBytes()));
    }

    Frame nextData() throws Exception {
      return until(2);
    }

    Frame until(int type) throws Exception {
      Frame frame;
      do {
        frame = next();
      } while (frame.type() != type);
      return frame;
    }

    void send(int type, long stream, Object json) {
      socket.send(FrameCodec.encode(new Frame(type, stream, JSON.writeValueAsBytes(json))).array());
    }

    void response(long stream, int status) {
      send(
          1,
          stream,
          Map.of("kind", "http", "status", status, "headers", Map.of("X-Test", List.of("a", "b"))));
    }

    void socketResponse(long stream, String protocol) {
      send(1, stream, Map.of("kind", "ws", "protocol", protocol));
    }

    void data(long stream, byte[] payload) {
      socket.send(FrameCodec.encode(new Frame(2, stream, payload)).array());
    }

    void window(long stream, int credit) {
      socket.send(
          FrameCodec.encode(new Frame(4, stream, ByteBuffer.allocate(4).putInt(credit).array()))
              .array());
    }

    void close(long stream, int code) {
      send(3, stream, Map.of("code", code, "reason", ""));
    }

    @Override
    public void close() {
      socket.socket.sendClose(1000, "").join();
    }
  }
}
