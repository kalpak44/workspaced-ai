package io.github.kalpak44.workspacedai.api.compute;

import java.util.UUID;

/**
 * A VM the VM manager keeps for a workspace.
 *
 * @param status PROVISIONING until the VM reports ready, then READY, or RESTARTING, or STOPPED
 * @param startupStep how far it has got while it is not ready; null when unknown
 */
public record ProvisionedVm(
    UUID id, UUID workspaceId, String serverType, String status, String startupStep) {

  public ProvisionedVm(UUID id, UUID workspaceId, String serverType, String status) {
    this(id, workspaceId, serverType, status, null);
  }
}
