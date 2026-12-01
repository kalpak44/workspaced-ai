package io.github.kalpak44.workspacedai.api.events;

import io.github.kalpak44.workspacedai.api.firewall.FirewallRequests;
import io.github.kalpak44.workspacedai.api.runtime.AgentHubClient;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

@Component
class VmEventHandler {
  private static final Logger LOG = LoggerFactory.getLogger(VmEventHandler.class);
  private static final Set<String> AREAS = Set.of("tasks", "instructions", "services", "variables");
  private final VmWorkspaces workspaces;
  private final FirewallRequests firewall;
  private final AgentHubClient hub;

  record Prepared(UUID workspaceId, String area, String requestId, String result) {}

  VmEventHandler(VmWorkspaces workspaces, FirewallRequests firewall, AgentHubClient hub) {
    this.workspaces = workspaces;
    this.firewall = firewall;
    this.hub = hub;
  }

  Prepared prepare(VmEventEntity event) {
    if (event.getType().equals("event.services.status")) {
      LOG.debug("Received service status event {} for VM {}", event.getId(), event.getVmId());
      return new Prepared(null, null, null, null);
    }
    var workspace = workspaces.workspace(event.getVmId());
    var payload = event.getPayload();
    return switch (event.getType()) {
      case "event.firewall.request" ->
          new Prepared(
              workspace,
              null,
              payload.required("requestId").asString(),
              firewall.carryOut(workspace, payload.required("text").asString()));
      case "event.files.changed" -> {
        var area = payload.required("area").asString();
        if (!AREAS.contains(area)) throw new IllegalArgumentException("unknown file area");
        yield new Prepared(workspace, area, null, null);
      }
      default -> throw new IllegalArgumentException("unsupported event type");
    };
  }

  void deliver(VmEventEntity event, Prepared prepared) {
    if (prepared.requestId() != null) {
      hub.firewallResult(event.getVmId(), prepared.requestId(), prepared.result());
    }
  }
}
