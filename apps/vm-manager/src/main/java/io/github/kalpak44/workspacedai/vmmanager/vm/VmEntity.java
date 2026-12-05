package io.github.kalpak44.workspacedai.vmmanager.vm;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.UUID;

/** A row of the {@code vm} table; {@link Vm} is what the rest of the app works with. */
@Entity
@Table(name = "vm")
public class VmEntity {

  @Id private UUID id;

  @Column(name = "workspace_id", nullable = false)
  private UUID workspaceId;

  @Column(name = "user_id", nullable = false)
  private UUID userId;

  @Column(name = "server_type", nullable = false)
  private String serverType;

  @Column(name = "server_id", nullable = false)
  private long serverId;

  @Enumerated(EnumType.STRING)
  @Column(nullable = false)
  private VmStatus status;

  private String ipv4;

  private String ipv6;

  @Column(name = "created_at", nullable = false)
  private Instant createdAt;

  @Column(name = "last_seen_at")
  private Instant lastSeenAt;

  @Enumerated(EnumType.STRING)
  @Column(name = "startup_step")
  private VmStartupStep startupStep;

  protected VmEntity() {
    // For JPA.
  }

  VmEntity(Vm vm) {
    this.id = vm.id();
    replace(vm);
  }

  void replace(Vm vm) {
    workspaceId = vm.workspaceId();
    userId = vm.userId();
    serverType = vm.serverType();
    serverId = vm.serverId();
    status = vm.status();
    ipv4 = vm.ipv4();
    ipv6 = vm.ipv6();
    createdAt = vm.createdAt();
    lastSeenAt = vm.lastSeenAt();
    startupStep = vm.startupStep();
  }

  Vm toVm() {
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
}
