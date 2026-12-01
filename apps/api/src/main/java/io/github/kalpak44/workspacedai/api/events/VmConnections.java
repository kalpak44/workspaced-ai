package io.github.kalpak44.workspacedai.api.events;

import java.util.Set;
import java.util.UUID;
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
  public Set<UUID> eventVmIds() {
    var snapshot = connections.findAllBy(PageRequest.of(0, 10_001));
    if (snapshot.size() > 10_000)
      throw new IllegalStateException("VM connections exceed their limit");
    return snapshot.stream()
        .filter(VmConnectionEntity::supportsEvents)
        .map(VmConnectionEntity::getVmId)
        .collect(Collectors.toUnmodifiableSet());
  }
}
