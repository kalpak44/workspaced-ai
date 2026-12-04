package io.github.kalpak44.workspacedai.vmmanager.vm;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.util.UUID;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

/** A row of the {@code vm_firewall} table: the inbound rules one VM is to apply. */
@Entity
@Table(name = "vm_firewall")
class VmFirewallEntity {

  @Id
  @Column(name = "vm_id")
  private UUID vmId;

  // The rules as JSON; the store reads and writes them with the app's own mapper.
  @JdbcTypeCode(SqlTypes.JSON)
  @Column(name = "rules", nullable = false)
  private String rules;

  protected VmFirewallEntity() {
    // For JPA.
  }

  String rules() {
    return rules;
  }

  void rules(String rules) {
    this.rules = rules;
  }
}
