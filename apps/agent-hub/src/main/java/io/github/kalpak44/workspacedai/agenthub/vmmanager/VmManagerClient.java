package io.github.kalpak44.workspacedai.agenthub.vmmanager;

import java.util.UUID;
import tools.jackson.databind.JsonNode;

/** The VM manager as this app uses it: what a VM's agent reports about itself, and asks for. */
public interface VmManagerClient {

  /**
   * @throws VmNotFoundException the VM manager has no such VM
   * @throws VmManagerException it could not be asked, or did not answer as expected
   */
  void ready(UUID vmId);

  default void ready(UUID vmId, Long revision) {
    ready(vmId);
  }

  /**
   * @param memory what the VM reported; null when it reported none
   * @return the VM's status as the VM manager now has it, and the rules it applies itself
   * @throws VmNotFoundException the VM manager has no such VM
   * @throws VmManagerException it could not be asked, or did not answer as expected
   */
  Heartbeat heartbeat(UUID vmId, VmMemory memory);

  default Heartbeat heartbeat(UUID vmId, VmMemory memory, JsonNode supervisor) {
    return heartbeat(vmId, memory);
  }

  default Heartbeat heartbeat(
      UUID vmId, VmMemory memory, JsonNode supervisor, JsonNode firewallReport) {
    return heartbeat(vmId, memory, supervisor);
  }

  /**
   * @return the VM manager's JSON body as it came, image and environment; it holds secret values,
   *     so it is never parsed, logged or kept
   * @throws VmNotFoundException the VM manager has no such VM
   * @throws VmManagerException.Unavailable it has no harness to hand out, or no Vault
   * @throws VmManagerException it could not be asked, or did not answer as expected
   */
  byte[] harness(UUID vmId);

  default JsonNode observeState(UUID vmId, long revision, boolean hello, boolean selected) {
    return null;
  }

  /** Records negotiated local-secret ownership before welcome; failures must fail negotiation. */
  default void rememberSecretCapability(UUID vmId) {
    throw new VmManagerException("secret capability ownership unavailable");
  }

  default void stateApplied(UUID vmId, long revision, String result) {}

  /**
   * @param step the startup step the VM's supervisor is at, already checked to be a plain name
   * @throws VmNotFoundException the VM manager has no such VM
   * @throws VmManagerException it could not be asked, or did not answer as expected
   */
  default void progress(UUID vmId, String step) {}
}
