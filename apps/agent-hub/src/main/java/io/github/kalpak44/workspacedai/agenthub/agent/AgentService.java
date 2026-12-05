package io.github.kalpak44.workspacedai.agenthub.agent;

import io.github.kalpak44.workspacedai.agenthub.AgentHubProperties;
import io.github.kalpak44.workspacedai.agenthub.vmmanager.Heartbeat;
import io.github.kalpak44.workspacedai.agenthub.vmmanager.VmManagerClient;
import io.github.kalpak44.workspacedai.agenthub.vmmanager.VmMemory;
import io.github.kalpak44.workspacedai.agenthub.vmmanager.VmNotFoundException;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.stereotype.Service;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Checks what an enrolled agent signs, then passes its report on to the VM manager. */
@Service
public class AgentService {

  private static final Pattern STEP = Pattern.compile("[A-Z_]{1,40}");

  private final Counter nonceClaims;
  private final LastSeenWriter lastSeen;
  private final AgentStore store;
  private final VmManagerClient vmManager;
  private final AgentHubProperties properties;
  private final Clock clock;
  private final JsonMapper json;

  public AgentService(
      AgentStore store,
      VmManagerClient vmManager,
      AgentHubProperties properties,
      Clock clock,
      JsonMapper json,
      MeterRegistry registry) {
    this.nonceClaims = registry.counter("agent.hub.nonce.claims");
    this.lastSeen = new LastSeenWriter(store, clock, properties.touchInterval(), registry);
    this.store = store;
    this.vmManager = vmManager;
    this.properties = properties;
    this.clock = clock;
    this.json = json;
  }

  /**
   * @throws SignatureRefusedException the request is not proven to come from the VM it names
   * @throws VmNotFoundException the VM manager no longer has the VM
   */
  public void ready(SignedRequest request) {
    var vmId = authenticate(request);
    lastSeen.touch(vmId);
    Long revision = null;
    try {
      var node = json.readTree(request.body()).path("revision");
      if (node.isIntegralNumber() && node.asLong() > 0) revision = node.asLong();
    } catch (RuntimeException _) {
      /* Legacy empty body has no revision proof. */
    }
    if (revision == null) vmManager.ready(vmId);
    else vmManager.ready(vmId, revision);
  }

  /**
   * As {@link #ready}, for the report sent every 30 seconds after it. The VM's memory reading is
   * passed on when the body carries a plausible one; any other body still counts as a heartbeat.
   *
   * @return the VM's status at the VM manager, so the VM learns when to restart its harness, and
   *     the inbound rules it applies itself
   */
  public Heartbeat heartbeat(SignedRequest request) {
    var vmId = authenticate(request);
    return heartbeat(vmId, request.body());
  }

  /** An already authenticated control connection; no nonce is claimed for its frames. */
  public Heartbeat heartbeat(UUID vmId, byte[] payload) {
    lastSeen.touch(vmId);
    JsonNode supervisor = null;
    JsonNode firewallReport = null;
    try {
      var body = json.readTree(payload);
      supervisor = body.path("supervisor");
      firewallReport = body.path("firewallReport");
    } catch (RuntimeException _) {
      /* A legacy heartbeat may have no body. */
    }
    return vmManager.heartbeat(vmId, memory(payload), supervisor, firewallReport);
  }

  // A malformed reading must not fail the heartbeat, or the VM would read it as the hub being
  // down and stop learning its status.
  private VmMemory memory(byte[] body) {
    if (body.length == 0) {
      return null;
    }
    try {
      var memory = json.readTree(body).path("memory");
      var total = memory.path("totalBytes");
      var available = memory.path("availableBytes");
      if (!whole(total) || !whole(available)) {
        return null;
      }
      var reading = new VmMemory(total.asLong(), available.asLong());
      var plausible =
          reading.totalBytes() > 0
              && reading.availableBytes() >= 0
              && reading.availableBytes() <= reading.totalBytes();
      return plausible ? reading : null;
    } catch (JacksonException _) {
      return null;
    }
  }

  /**
   * As {@link #ready}, for the startup step the VM is at while it brings its harness up. A body
   * naming no plausible step is dropped rather than refused: progress is only ever shown.
   */
  public void progress(SignedRequest request) {
    var vmId = authenticate(request);
    lastSeen.touch(vmId);
    String step;
    try {
      step = json.readTree(request.body()).path("step").asString("");
    } catch (RuntimeException _) {
      return;
    }
    if (STEP.matcher(step).matches()) {
      vmManager.progress(vmId, step);
    }
  }

  /**
   * As {@link #ready}, for the VM fetching what its harness runs with.
   *
   * @return the VM manager's body unparsed, since it carries the VM's secret values
   */
  public byte[] harness(SignedRequest request) {
    var vmId = authenticate(request);
    lastSeen.touch(vmId);
    return vmManager.harness(vmId);
  }

  /**
   * Checks the handshake of a tunnel worker socket, which counts as the VM being seen; there is
   * nothing to pass on.
   *
   * @return the VM the handshake is proven to come from
   */
  public UUID connect(SignedRequest request) {
    var vmId = authenticate(request);
    lastSeen.touch(vmId);
    return vmId;
  }

  /** Bind a control connection to the exact key that authenticated its upgrade. */
  public Identity connectControl(SignedRequest request) {
    return authenticate(request, true);
  }

  public record Identity(UUID vmId, byte[] publicKey) {
    @Override
    public boolean equals(Object other) {
      return other instanceof Identity identity
          && Objects.equals(vmId, identity.vmId)
          && Arrays.equals(publicKey, identity.publicKey);
    }

    @Override
    public int hashCode() {
      return 31 * Objects.hashCode(vmId) + Arrays.hashCode(publicKey);
    }

    @Override
    public String toString() {
      return "Identity[vmId=" + vmId + ", publicKey=" + Arrays.toString(publicKey) + "]";
    }
  }

  /** The VM the request is proven to come from. */
  UUID authenticate(SignedRequest request) {
    return authenticate(request, false).vmId();
  }

  private Identity authenticate(SignedRequest request, boolean recordSeen) {
    if (request.vmId() == null || request.timestamp() == null || request.signature() == null) {
      throw new SignatureRefusedException("the request is not signed");
    }
    var vmId = parseVmId(request.vmId());
    var key =
        store
            .publicKey(vmId)
            .orElseThrow(() -> new SignatureRefusedException("VM " + vmId + " has no agent"));
    var signed = request.signature().split(":", -1);
    if (signed.length != 2 || !signed[0].matches("[A-Za-z0-9_-]{26,64}")) {
      throw new SignatureRefusedException("a signed nonce is required");
    }
    var nonce = signed[0];
    var timestamp = parseTimestamp(request.timestamp());
    checkTimestamp(timestamp);
    var message =
        String.join(
            "\n",
            request.method(),
            request.path(),
            request.timestamp(),
            HexFormat.of().formatHex(Hashes.sha256(request.body())),
            nonce);
    if (!Ed25519Keys.verify(
        Ed25519Keys.decode(key),
        message.getBytes(StandardCharsets.UTF_8),
        decodeSignature(signed[1]))) {
      throw new SignatureRefusedException("the signature does not verify");
    }
    if (!store.claimNonce(vmId, nonce, timestamp.plus(properties.signatureSkew()))) {
      throw new SignatureRefusedException("the signed nonce has already been used");
    }
    nonceClaims.increment();
    // A blocked database claim must not revive a request after its acceptance window closes.
    checkTimestamp(timestamp);
    if (recordSeen) lastSeen.touch(vmId);
    return new Identity(vmId, key);
  }

  private void checkTimestamp(Instant timestamp) {
    var age = Duration.between(timestamp, clock.instant()).abs();
    if (age.compareTo(properties.signatureSkew()) > 0) {
      throw new SignatureRefusedException("the timestamp is too far from this server's clock");
    }
  }

  private static boolean whole(JsonNode value) {
    return value.isIntegralNumber() && value.canConvertToLong();
  }

  private static UUID parseVmId(String vmId) {
    try {
      return UUID.fromString(vmId);
    } catch (IllegalArgumentException _) {
      throw new SignatureRefusedException("X-Agent-Vm is not a VM id");
    }
  }

  private static Instant parseTimestamp(String timestamp) {
    if (!timestamp.matches("\\d{1,12}")) {
      throw new SignatureRefusedException("X-Agent-Timestamp is not unix seconds");
    }
    return Instant.ofEpochSecond(Long.parseLong(timestamp));
  }

  private static byte[] decodeSignature(String signature) {
    try {
      return Base64.getDecoder().decode(signature);
    } catch (IllegalArgumentException _) {
      throw new SignatureRefusedException("X-Agent-Signature-V2 is not base64");
    }
  }
}
