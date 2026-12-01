package io.github.kalpak44.workspacedai.agenthub.control;

import io.github.kalpak44.workspacedai.agenthub.agent.AgentRepository;
import io.github.kalpak44.workspacedai.agenthub.agent.AgentService.Identity;
import java.time.Instant;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/** PostgreSQL ownership is fenced by (pod, connected_at), including same-pod replacements. */
@Repository
@Transactional
public class ConnectionStore {
  public record Owner(UUID vmId, String pod, Instant connectedAt) {}

  public record Live(Owner owner, byte[] publicKey) {
    @Override
    public boolean equals(Object other) {
      return other instanceof Live live
          && Objects.equals(owner, live.owner)
          && Arrays.equals(publicKey, live.publicKey);
    }

    @Override
    public int hashCode() {
      return 31 * Objects.hashCode(owner) + Arrays.hashCode(publicKey);
    }

    @Override
    public String toString() {
      return "Live[owner=" + owner + ", publicKey=" + Arrays.toString(publicKey) + "]";
    }
  }

  private final ConnectionRepository connections;
  private final AgentRepository agents;

  public ConnectionStore(ConnectionRepository connections, AgentRepository agents) {
    this.connections = connections;
    this.agents = agents;
  }

  public Owner claim(Identity identity, String pod) {
    // Enrollment deletion takes this same row lock. Recheck the key actually authenticated.
    var agent = agents.findLockedByVmId(identity.vmId()).orElse(null);
    if (agent == null || !Arrays.equals(agent.getPublicKey(), identity.publicKey())) return null;
    connections.claim(identity.vmId(), pod);
    return new Owner(identity.vmId(), pod, connections.connectedAt(identity.vmId()));
  }

  public boolean hello(Owner owner, String version, List<String> capabilities) {
    return connections.hello(
            owner.vmId(),
            owner.pod(),
            owner.connectedAt(),
            version,
            capabilities.toArray(String[]::new))
        == 1;
  }

  public boolean harnessEvents(Owner owner, boolean enabled) {
    return connections.harnessEvents(owner.vmId(), owner.pod(), owner.connectedAt(), enabled) == 1;
  }

  @Transactional(readOnly = true)
  public boolean current(Owner owner, Identity identity) {
    return connections.isCurrent(
        owner.vmId(), owner.pod(), owner.connectedAt(), identity.publicKey());
  }

  @Transactional(readOnly = true)
  public Optional<Owner> owner(UUID vmId) {
    return connections.findById(vmId).map(c -> new Owner(vmId, c.getPod(), c.getConnectedAt()));
  }

  /** Registry capability is only a routing hint; the holding pod checks negotiation in memory. */
  @Transactional(readOnly = true)
  public Optional<Owner> streamOwner(UUID vmId) {
    return connections
        .findById(vmId)
        .filter(c -> Arrays.asList(c.getCapabilities()).contains("streams.v1"))
        .map(c -> new Owner(vmId, c.getPod(), c.getConnectedAt()));
  }

  /** One snapshot per pod, rather than a query per idle connection on every sweep. */
  @Transactional(readOnly = true)
  public Map<UUID, Live> live(String pod) {
    var result = new HashMap<UUID, Live>();
    for (var connection : connections.findLiveByPod(pod)) {
      var vmId = connection.getVmId();
      result.put(
          vmId,
          new Live(new Owner(vmId, pod, connection.getConnectedAt()), connection.getPublicKey()));
    }
    return result;
  }

  public void remove(Owner owner) {
    connections.removeOwned(owner.vmId(), owner.pod(), owner.connectedAt());
  }

  public void removePod(String pod) {
    connections.deleteByPod(pod);
  }
}
