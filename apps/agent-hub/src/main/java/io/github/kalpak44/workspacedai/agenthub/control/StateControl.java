package io.github.kalpak44.workspacedai.agenthub.control;

import io.github.kalpak44.workspacedai.agenthub.vmmanager.VmManagerClient;
import java.util.UUID;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

/** No desired-state database or secret material is kept at the gateway. */
@Component
class StateControl {
  private final VmManagerClient manager;

  StateControl(VmManagerClient manager) {
    this.manager = manager;
  }

  JsonNode observe(UUID vmId, JsonNode payload, boolean hello, boolean selected) {
    return manager.observeState(vmId, payload.path("observedRevision").asLong(), hello, selected);
  }

  void applied(UUID vmId, JsonNode payload) {
    manager.stateApplied(vmId, payload.path("revision").asLong(), payload.path("result").asText());
  }
}
