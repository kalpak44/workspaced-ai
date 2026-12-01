package io.github.kalpak44.workspacedai.api.events;

import io.github.kalpak44.workspacedai.api.compute.VmManager;
import java.time.Clock;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/** A short, bounded snapshot from the VM manager API; never reads its database. */
@Component
public class VmWorkspaces {
  private final VmManager manager;
  private final VmConnections connections;
  private final EventFeatures features;
  private final Clock clock;
  private Map<UUID, UUID> workspaces = Map.of();
  private Instant expiresAt = Instant.MIN;

  VmWorkspaces(VmManager manager, VmConnections connections, EventFeatures features, Clock clock) {
    this.manager = manager;
    this.connections = connections;
    this.features = features;
    this.clock = clock;
  }

  public UUID workspace(UUID vmId) {
    var workspace = snapshot().get(vmId);
    if (workspace == null) throw new IllegalStateException("event VM has no workspace");
    return workspace;
  }

  public List<UUID> polled(List<UUID> selected) {
    if (!features.eventsV1() || selected.isEmpty()) return selected;
    return excluding(selected, connections.eventVmIds());
  }

  public List<UUID> polledTasks(List<UUID> selected) {
    if (!features.eventsV1() || selected.isEmpty()) return selected;
    return excluding(selected, connections.taskVmIds());
  }

  private List<UUID> excluding(List<UUID> selected, Set<UUID> eventVms) {
    if (eventVms.isEmpty()) return selected;
    var snapshot = snapshot();
    if (!snapshot.keySet().containsAll(eventVms)) {
      throw new IllegalStateException("event VM mapping is not available yet");
    }
    var excluded = eventVms.stream().map(snapshot::get).collect(Collectors.toSet());
    return selected.stream().filter(id -> !excluded.contains(id)).toList();
  }

  public Set<UUID> harnessEvents() {
    if (!features.eventsV1() || !features.harnessEventsV1()) return Set.of();
    try {
      var eventVms = connections.harnessEventVmIds();
      if (eventVms.isEmpty()) return Set.of();
      var mapping = snapshot();
      return eventVms.stream()
          .map(mapping::get)
          .filter(Objects::nonNull)
          .collect(Collectors.toUnmodifiableSet());
    } catch (RuntimeException _) {
      // A failed registry or VM lookup must preserve the legacy recovery frequency.
      LoggerFactory.getLogger(VmWorkspaces.class)
          .debug("Harness event sweep selection unavailable");
      return Set.of();
    }
  }

  private synchronized Map<UUID, UUID> snapshot() {
    if (clock.instant().isBefore(expiresAt)) return workspaces;
    var listed = manager.vms();
    if (listed.size() > 10_000) throw new IllegalStateException("VM snapshot exceeds its limit");
    var refreshed = new HashMap<UUID, UUID>();
    listed.forEach(vm -> refreshed.put(vm.id(), vm.workspaceId()));
    workspaces = Map.copyOf(refreshed);
    expiresAt = clock.instant().plusSeconds(5);
    return workspaces;
  }
}
