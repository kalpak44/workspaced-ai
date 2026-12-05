package io.github.kalpak44.workspacedai.agenthub.agent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.kalpak44.workspacedai.agenthub.AgentHubProperties;
import io.github.kalpak44.workspacedai.agenthub.MutableClock;
import io.github.kalpak44.workspacedai.agenthub.vmmanager.Heartbeat;
import io.github.kalpak44.workspacedai.agenthub.vmmanager.VmManagerClient;
import io.github.kalpak44.workspacedai.agenthub.vmmanager.VmMemory;
import io.github.kalpak44.workspacedai.agenthub.vmmanager.VmNotFoundException;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

class AgentServiceTest {

  static final String READY = "/api/v1/agent/ready";
  static final String HEARTBEAT = "/api/v1/agent/heartbeat";
  static final String HARNESS_ROUTE = "/api/v1/agent/harness";
  static final byte[] HARNESS = "{\"image\":\"h\",\"environment\":{}}".getBytes();

  final SimpleMeterRegistry meters = new SimpleMeterRegistry();
  final MutableClock clock = new MutableClock(Instant.parse("2026-11-14T10:00:00Z"));
  final InMemoryAgentStore store = new InMemoryAgentStore();
  final List<String> reports = new CopyOnWriteArrayList<>();
  final List<String> bindings = new CopyOnWriteArrayList<>();
  final List<UUID> gone = new CopyOnWriteArrayList<>();
  final List<String> memories = new CopyOnWriteArrayList<>();
  final VmManagerClient vmManager =
      new VmManagerClient() {
        @Override
        public void ready(UUID vmId) {
          report("ready", vmId);
        }

        @Override
        public void ready(UUID vmId, Long revision) {
          bindings.add(revision.toString());
          report("ready-binding", vmId);
        }

        @Override
        public Heartbeat heartbeat(UUID vmId, VmMemory memory) {
          report("heartbeat", vmId);
          memories.add(memory == null ? "none" : memory.toString());
          return new Heartbeat("RESTARTING", null);
        }

        @Override
        public void progress(UUID vmId, String step) {
          report("progress " + step, vmId);
        }

        @Override
        public byte[] harness(UUID vmId) {
          report("harness", vmId);
          return HARNESS;
        }

        private void report(String kind, UUID vmId) {
          if (gone.contains(vmId)) {
            throw new VmNotFoundException(vmId);
          }
          reports.add(kind + " " + vmId);
        }
      };
  final AgentHubProperties properties =
      new AgentHubProperties(
          URI.create("http://vm-manager"),
          Duration.ofMinutes(30),
          Duration.ofSeconds(60),
          Duration.ofSeconds(10),
          Duration.ofSeconds(10),
          64,
          Duration.ofMinutes(1));
  final AgentService service =
      new AgentService(store, vmManager, properties, clock, JsonMapper.builder().build(), meters);
  final TestAgent agent = new TestAgent();
  final UUID vm = UUID.randomUUID();

  AgentServiceTest() {
    store.keys.put(vm, agent.rawPublicKey());
  }

  SignedRequest signed(String path, long timestamp) {
    return signed(path, timestamp, "");
  }

  SignedRequest signed(String path, long timestamp, String body) {
    var bytes = body.getBytes(StandardCharsets.UTF_8);
    return new SignedRequest(
        vm.toString(),
        Long.toString(timestamp),
        agent.sign("POST", path, timestamp, bytes),
        "POST",
        path,
        bytes);
  }

  long now() {
    return clock.instant().getEpochSecond();
  }

  @Test
  void passesOnlyAPlausibleStartupStep() {
    var route = "/api/v1/agent/progress";
    service.progress(signed(route, now(), "{\"step\":\"HARNESS_INSTALL\"}"));
    service.progress(signed(route, now(), "{\"step\":\"rm -rf /\"}"));
    service.progress(signed(route, now(), "not json"));
    service.progress(signed(route, now()));

    assertThat(reports).containsExactly("progress HARNESS_INSTALL " + vm);
    assertThatThrownBy(() -> service.progress(signed(route, now() - 3600, "{}")))
        .isInstanceOf(SignatureRefusedException.class);
  }

  @Test
  void metersSuccessfulNonceClaimsAndTouchesWithoutCountingReplayWrites() {
    var request = signed(READY, now());
    service.ready(request);
    assertThatThrownBy(() -> service.ready(request)).isInstanceOf(SignatureRefusedException.class);
    assertThat(meters.get("agent.hub.nonce.claims").counter().count()).isEqualTo(1);
    assertThat(meters.get("agent.hub.touch.writes").counter().count()).isEqualTo(1);
    assertThat(meters.get("agent.hub.touch.skipped").counter().count()).isZero();
    assertThat(meters.getMeters()).allSatisfy(m -> assertThat(m.getId().getTags()).isEmpty());
  }

  @Test
  void throttlesAllFourEntryPointsButStillAuthenticatesAndForwardsEveryRequest() {
    var firstSeen = clock.instant();
    service.ready(signed(READY, now()));
    assertThat(store.touches).containsExactly(vm);
    assertThat(store.lastSeen).containsEntry(vm, firstSeen);

    clock.advance(Duration.ofSeconds(59));
    service.heartbeat(signed(HEARTBEAT, now()));
    service.harness(signed(HARNESS_ROUTE, now()));
    service.connect(signed("/api/v1/agent/tunnel", now()));
    assertThat(store.touches).containsExactly(vm);
    assertThat(store.lastSeen).containsEntry(vm, firstSeen);
    assertThat(store.nonces).hasSize(4);
    assertThat(reports).containsExactly("ready " + vm, "heartbeat " + vm, "harness " + vm);

    clock.advance(Duration.ofSeconds(1));
    service.connect(signed("/api/v1/agent/tunnel", now()));
    assertThat(store.touches).containsExactly(vm, vm);
    assertThat(store.lastSeen).containsEntry(vm, clock.instant());
    assertThat(meters.get("agent.hub.touch.writes").counter().count()).isEqualTo(2);
    assertThat(meters.get("agent.hub.touch.skipped").counter().count()).isEqualTo(3);
    assertThat(meters.get("agent.hub.nonce.claims").counter().count()).isEqualTo(5);
  }

  @Test
  void throttlesDifferentVmsIndependently() {
    var otherVm = UUID.randomUUID();
    store.keys.put(otherVm, agent.rawPublicKey());
    var request = signed(READY, now());
    var otherRequest =
        new SignedRequest(
            otherVm.toString(),
            request.timestamp(),
            request.signature(),
            request.method(),
            request.path(),
            request.body());
    service.ready(signed(READY, now()));
    service.ready(otherRequest);
    service.ready(signed(READY, now()));
    assertThat(store.touches).containsExactly(vm, otherVm);
    assertThat(meters.get("agent.hub.touch.writes").counter().count()).isEqualTo(2);
    assertThat(meters.get("agent.hub.touch.skipped").counter().count()).isEqualTo(1);
  }

  @Test
  void concurrentCallsWriteAtMostOncePerInterval() throws Exception {
    for (var interval = 0; interval < 2; interval++) {
      var requests =
          IntStream.range(0, 32).mapToObj(_ -> signed("/api/v1/agent/tunnel", now())).toList();
      var start = new CountDownLatch(1);
      try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
        var calls =
            requests.stream()
                .map(
                    request ->
                        workers.submit(
                            () -> {
                              start.await();
                              return service.connect(request);
                            }))
                .toList();
        start.countDown();
        for (var call : calls) assertThat(call.get(10, TimeUnit.SECONDS)).isEqualTo(vm);
      }
      assertThat(store.touches).hasSize(interval + 1);
      clock.advance(Duration.ofMinutes(1));
    }
    assertThat(meters.get("agent.hub.touch.writes").counter().count()).isEqualTo(2);
    assertThat(meters.get("agent.hub.touch.skipped").counter().count()).isEqualTo(62);
    assertThat(meters.get("agent.hub.nonce.claims").counter().count()).isEqualTo(64);
  }

  @Test
  void refusesARevokedAgentEvenWhenItsTouchWouldBeSkipped() {
    service.ready(signed(READY, now()));
    store.delete(vm);
    var request = signed(READY, now());
    assertThatThrownBy(() -> service.ready(request)).isInstanceOf(SignatureRefusedException.class);
    assertThat(store.touches).containsExactly(vm);
    assertThat(meters.get("agent.hub.touch.skipped").counter().count()).isZero();
  }

  @Test
  void refusesAReplayAcrossServiceInstancesButAllowsFreshRequestsInTheSameSecond() {
    var request = signed(HARNESS_ROUTE, now());
    assertThat(service.harness(request)).isEqualTo(HARNESS);
    var otherHub =
        new AgentService(store, vmManager, properties, clock, JsonMapper.builder().build(), meters);
    assertThatThrownBy(() -> otherHub.harness(request))
        .isInstanceOf(SignatureRefusedException.class)
        .hasMessageContaining("already been used");
    assertThat(otherHub.harness(signed(HARNESS_ROUTE, now()))).isEqualTo(HARNESS);
    assertThat(reports).containsExactly("harness " + vm, "harness " + vm);
    assertThat(store.touches).containsExactly(vm, vm);
    assertThat(meters.get("agent.hub.touch.writes").counter().count()).isEqualTo(2);
  }

  @Test
  void authenticatesTheNonceBeforeConsumingIt() {
    var request = signed(READY, now());
    var signature = request.signature();
    var tampered =
        new SignedRequest(
            request.vmId(),
            request.timestamp(),
            "abcdefghijklmnopqrstuvwxyz:" + signature.substring(signature.indexOf(':') + 1),
            request.method(),
            request.path(),
            request.body());
    assertThatThrownBy(() -> service.ready(tampered)).isInstanceOf(SignatureRefusedException.class);
    assertThat(store.nonces).isEmpty();
    service.ready(request);
    assertThat(store.nonces).hasSize(1);
  }

  @Test
  void keepsFutureDatedNoncesThroughTheirEntireAcceptanceWindow() {
    var request = signed(READY, now() + 60);
    service.ready(request);
    assertThat(store.nonces.values()).containsExactly(clock.instant().plusSeconds(120));
    clock.advance(Duration.ofSeconds(120));
    assertThatThrownBy(() -> service.ready(request))
        .isInstanceOf(SignatureRefusedException.class)
        .hasMessageContaining("already been used");
    clock.advance(Duration.ofSeconds(1));
    assertThatThrownBy(() -> service.ready(request))
        .isInstanceOf(SignatureRefusedException.class)
        .hasMessageContaining("timestamp");
  }

  @Test
  void refusesARequestThatExpiresWhileItsDatabaseClaimIsBlocked() {
    var slowStore =
        new InMemoryAgentStore() {
          @Override
          public boolean claimNonce(UUID vmId, String nonce, Instant expiresAt) {
            clock.advance(Duration.ofMinutes(3));
            return super.claimNonce(vmId, nonce, expiresAt);
          }
        };
    slowStore.keys.put(vm, agent.rawPublicKey());
    var slowHub =
        new AgentService(
            slowStore, vmManager, properties, clock, JsonMapper.builder().build(), meters);
    var request = signed(READY, now());
    assertThatThrownBy(() -> slowHub.ready(request))
        .isInstanceOf(SignatureRefusedException.class)
        .hasMessageContaining("timestamp");
    assertThat(reports).isEmpty();
  }

  @Test
  void aFailedActionStillConsumesTheNonceAndItsRetryNeedsAFreshSignature() {
    var request = signed(READY, now());
    gone.add(vm);
    assertThatThrownBy(() -> service.ready(request)).isInstanceOf(VmNotFoundException.class);
    gone.clear();
    assertThatThrownBy(() -> service.ready(request))
        .isInstanceOf(SignatureRefusedException.class)
        .hasMessageContaining("already been used");
    service.ready(signed(READY, now()));
    assertThat(reports).containsExactly("ready " + vm);
  }

  @Test
  void refusesLegacySignaturesWithoutANonce() {
    var request = signed(READY, now());
    var legacy =
        new SignedRequest(
            request.vmId(),
            request.timestamp(),
            request.signature().split(":")[1],
            request.method(),
            request.path(),
            request.body());
    assertThatThrownBy(() -> service.ready(legacy)).isInstanceOf(SignatureRefusedException.class);
    assertThat(store.nonces).isEmpty();
  }

  @Test
  void passesSignedReportsOnAndRecordsWhenTheVmWasSeen() {
    service.ready(signed(READY, now()));
    clock.advance(Duration.ofMinutes(1));
    service.heartbeat(signed(HEARTBEAT, now()));
    assertThat(reports).containsExactly("ready " + vm, "heartbeat " + vm);
    assertThat(store.lastSeen).containsEntry(vm, clock.instant());
  }

  @Test
  void passesARevisionProvenReadinessToTheBindingRoute() {
    service.ready(signed(READY, now(), "{\"revision\":42}"));
    assertThat(bindings).containsExactly("42");
    assertThat(reports).containsExactly("ready-binding " + vm);
  }

  @Test
  void fallsBackToTheLegacyReadyReportWithoutAUsableRevision() {
    service.ready(signed(READY, now(), "not json"));
    service.ready(signed(READY, now(), "{\"revision\":0}"));
    service.ready(signed(READY, now(), "{}"));
    assertThat(bindings).isEmpty();
    assertThat(reports).containsExactly("ready " + vm, "ready " + vm, "ready " + vm);
  }

  @Test
  void passesOnAPlausibleMemoryReadingOnly() {
    service.heartbeat(
        signed(HEARTBEAT, now(), "{\"memory\":{\"totalBytes\":4096,\"availableBytes\":1024}}"));
    service.heartbeat(signed(HEARTBEAT, now()));
    service.heartbeat(signed(HEARTBEAT, now(), "not json"));
    service.heartbeat(
        signed(HEARTBEAT, now(), "{\"memory\":{\"totalBytes\":1024,\"availableBytes\":4096}}"));
    service.heartbeat(
        signed(HEARTBEAT, now(), "{\"memory\":{\"totalBytes\":\"4096\",\"availableBytes\":1}}"));
    assertThat(memories)
        .containsExactly(new VmMemory(4096, 1024).toString(), "none", "none", "none", "none");
  }

  @Test
  void answersTheHeartbeatWithTheVmsStatus() {
    assertThat(service.heartbeat(signed(HEARTBEAT, now())).status()).isEqualTo("RESTARTING");
  }

  @Test
  void handsAProvenVmItsHarnessAndNoOtherOne() {
    assertThat(service.harness(signed(HARNESS_ROUTE, now()))).isSameAs(HARNESS);
    assertThat(store.lastSeen).containsEntry(vm, clock.instant());
    var heartbeat = signed(HEARTBEAT, now());
    var replayed =
        new SignedRequest(
            heartbeat.vmId(),
            heartbeat.timestamp(),
            heartbeat.signature(),
            "POST",
            HARNESS_ROUTE,
            new byte[0]);
    assertThatThrownBy(() -> service.harness(replayed))
        .isInstanceOf(SignatureRefusedException.class);
    assertThat(reports).containsExactly("harness " + vm);
  }

  @Test
  void acceptsAClockSkewOfUpToTheLimitEitherWay() {
    service.heartbeat(signed(HEARTBEAT, now() - 60));
    service.heartbeat(signed(HEARTBEAT, now() + 60));
    var signedRequest = signed(HEARTBEAT, now() - 61);
    assertThatThrownBy(() -> service.heartbeat(signedRequest))
        .isInstanceOf(SignatureRefusedException.class);
    var signedRequest2 = signed(HEARTBEAT, now() + 61);
    assertThatThrownBy(() -> service.heartbeat(signedRequest2))
        .isInstanceOf(SignatureRefusedException.class);
  }

  @Test
  void signsTheBodyToo() {
    var body = "{\"x\":1}".getBytes(StandardCharsets.UTF_8);
    var ts = now();
    var request =
        new SignedRequest(
            vm.toString(),
            Long.toString(ts),
            agent.sign("POST", READY, ts, body),
            "POST",
            READY,
            body);
    assertThat(service.authenticate(request)).isEqualTo(vm);
    var tampered =
        new SignedRequest(
            request.vmId(),
            request.timestamp(),
            request.signature(),
            "POST",
            READY,
            "{\"x\":2}".getBytes(StandardCharsets.UTF_8));
    assertThatThrownBy(() -> service.authenticate(tampered))
        .isInstanceOf(SignatureRefusedException.class);
  }

  @Test
  void refusesASignatureForAnotherRouteOrKey() {
    var ts = now();
    var otherRoute =
        new SignedRequest(
            vm.toString(),
            Long.toString(ts),
            signed(READY, ts).signature(),
            "POST",
            HEARTBEAT,
            new byte[0]);
    assertThatThrownBy(() -> service.heartbeat(otherRoute))
        .isInstanceOf(SignatureRefusedException.class);
    var otherKey =
        new SignedRequest(
            vm.toString(),
            Long.toString(ts),
            new TestAgent().sign("POST", READY, ts, new byte[0]),
            "POST",
            READY,
            new byte[0]);
    assertThatThrownBy(() -> service.ready(otherKey)).isInstanceOf(SignatureRefusedException.class);
    assertThat(reports).isEmpty();
  }

  @Test
  void refusesMissingOrMalformedHeadersAndUnknownVms() {
    var ts = Long.toString(now());
    var good = signed(READY, now()).signature();
    for (var request :
        List.of(
            new SignedRequest(null, ts, good, "POST", READY, new byte[0]),
            new SignedRequest(vm.toString(), null, good, "POST", READY, new byte[0]),
            new SignedRequest(vm.toString(), ts, null, "POST", READY, new byte[0]),
            new SignedRequest("not-a-uuid", ts, good, "POST", READY, new byte[0]),
            new SignedRequest(vm.toString(), "-5", good, "POST", READY, new byte[0]),
            new SignedRequest(vm.toString(), ts, "%%%", "POST", READY, new byte[0]),
            new SignedRequest(
                UUID.randomUUID().toString(), ts, good, "POST", READY, new byte[0]))) {
      assertThatThrownBy(() -> service.ready(request))
          .isInstanceOf(SignatureRefusedException.class);
    }
    assertThat(reports).isEmpty();
  }

  @Test
  void reportsAVmTheVmManagerNoLongerHas() {
    gone.add(vm);
    var signedRequest3 = signed(READY, now());
    assertThatThrownBy(() -> service.ready(signedRequest3)).isInstanceOf(VmNotFoundException.class);
  }
}
