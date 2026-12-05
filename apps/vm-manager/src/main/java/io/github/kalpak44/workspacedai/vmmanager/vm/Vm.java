package io.github.kalpak44.workspacedai.vmmanager.vm;

import java.time.Instant;
import java.util.UUID;

/**
 * A VM one workspace runs on. The domain model: what the API answers is {@code VmDto}, so this can
 * change without changing the contract.
 *
 * @param workspaceId the workspace it runs; also a label on its Hetzner server
 * @param userId who owns that workspace; also a label on its Hetzner server
 * @param serverId the Hetzner server it runs as
 * @param ipv4 its public address; null until it has one
 * @param ipv6 the address it answers on in its public /64; null until it has one
 * @param lastSeenAt when it last reported ready or a heartbeat; null before it has
 * @param startupStep how far it has got while it is not ready; null when unknown or ready
 */
public record Vm(
    UUID id,
    UUID workspaceId,
    UUID userId,
    String serverType,
    long serverId,
    VmStatus status,
    String ipv4,
    String ipv6,
    Instant createdAt,
    Instant lastSeenAt,
    VmStartupStep startupStep) {

  public Vm(
      UUID id,
      UUID workspaceId,
      UUID userId,
      String serverType,
      long serverId,
      VmStatus status,
      String ipv4,
      String ipv6,
      Instant createdAt,
      Instant lastSeenAt) {
    this(
        id,
        workspaceId,
        userId,
        serverType,
        serverId,
        status,
        ipv4,
        ipv6,
        createdAt,
        lastSeenAt,
        null);
  }

  /** The cloud it runs in; every VM is a Hetzner server until a second provider exists. */
  public ComputeProvider provider() {
    return ComputeProvider.HETZNER;
  }

  Vm withStatus(VmStatus status) {
    return new Vm(
        id,
        workspaceId,
        userId,
        serverType,
        serverId,
        status,
        ipv4,
        ipv6,
        createdAt,
        lastSeenAt,
        startupStep);
  }

  Vm seen(VmStatus status, Instant at) {
    return new Vm(
        id,
        workspaceId,
        userId,
        serverType,
        serverId,
        status,
        ipv4,
        ipv6,
        createdAt,
        at,
        startupStep);
  }

  Vm withStartupStep(VmStartupStep step) {
    return new Vm(
        id,
        workspaceId,
        userId,
        serverType,
        serverId,
        status,
        ipv4,
        ipv6,
        createdAt,
        lastSeenAt,
        step);
  }
}
