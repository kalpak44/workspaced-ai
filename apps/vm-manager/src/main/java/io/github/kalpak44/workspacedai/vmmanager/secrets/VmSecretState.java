package io.github.kalpak44.workspacedai.vmmanager.secrets;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.Arrays;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

@Entity
@Table(name = "vm_secret_state", schema = "vm_manager")
class VmSecretState {
  @Id
  @Column(name = "vm_id")
  private UUID vmId;

  @Column(name = "migrated", nullable = false)
  private boolean migrated;

  @JdbcTypeCode(SqlTypes.ARRAY)
  @Column(name = "names", nullable = false, columnDefinition = "text[]")
  private String[] names;

  @Column(name = "lease_token")
  private UUID leaseToken;

  @Column(name = "lease_until")
  private Instant leaseUntil;

  protected VmSecretState() {
    // For JPA.
  }

  VmSecretState(UUID vmId) {
    this.vmId = vmId;
    this.names = new String[0];
  }

  public UUID getVmId() {
    return vmId;
  }

  public boolean isMigrated() {
    return migrated;
  }

  Set<String> names() {
    return Set.copyOf(Arrays.asList(names));
  }

  boolean leased(Instant now) {
    return leaseUntil != null && leaseUntil.isAfter(now);
  }

  boolean owned(UUID token) {
    return token.equals(leaseToken);
  }

  void acquire(UUID token, Instant until) {
    leaseToken = token;
    leaseUntil = until;
  }

  void release() {
    leaseToken = null;
    leaseUntil = null;
  }

  void remember(String name) {
    var next = new TreeSet<>(names());
    next.add(name);
    names = next.toArray(String[]::new);
  }

  void forget(String name) {
    var next = new TreeSet<>(names());
    next.remove(name);
    names = next.toArray(String[]::new);
  }

  void migrated(Set<String> copied) {
    names = copied.stream().sorted().toArray(String[]::new);
    migrated = true;
  }
}
