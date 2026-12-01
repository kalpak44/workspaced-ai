package io.github.kalpak44.workspacedai.api.events;

import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
class VmConnections {
  private final VmConnectionRepository connections;

  VmConnections(VmConnectionRepository connections) {
    this.connections = connections;
  }

  @Transactional(readOnly = true)
  public Set<UUID> harnessEventVmIds() {
    return snapshot().stream()
        .filter(VmConnectionEntity::supportsHarnessEvents)
        .map(VmConnectionEntity::getVmId)
        .collect(Collectors.toUnmodifiableSet());
  }

  @Transactional(readOnly = true)
  public Set<UUID> eventVmIds() {
    return supporting(VmConnectionEntity::supportsEvents);
  }

  @Transactional(readOnly = true)
  public Set<UUID> taskVmIds() {
    return supporting(VmConnectionEntity::supportsTasks);
  }

  private Set<UUID> supporting(Predicate<VmConnectionEntity> capability) {
    return snapshot().stream()
        .filter(capability)
        .map(VmConnectionEntity::getVmId)
        .collect(Collectors.toUnmodifiableSet());
  }

  private List<VmConnectionEntity> snapshot() {
    var snapshot = connections.findAllBy(PageRequest.of(0, 10_001));
    if (snapshot.size() > 10_000)
      throw new IllegalStateException("VM connections exceed their limit");
    return snapshot;
  }
}
