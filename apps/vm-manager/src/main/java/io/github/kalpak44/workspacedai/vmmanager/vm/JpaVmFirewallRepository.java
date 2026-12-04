package io.github.kalpak44.workspacedai.vmmanager.vm;

import io.github.kalpak44.workspacedai.vmmanager.hetzner.FirewallRule;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

/** Keeps each VM's rules in one row beside it, deleted with the VM by the foreign key. */
@Repository
@Transactional
class JpaVmFirewallRepository implements VmFirewallRepository {

  private final VmFirewallEntityRepository firewalls;
  private final JsonMapper json;

  JpaVmFirewallRepository(VmFirewallEntityRepository firewalls, JsonMapper json) {
    this.firewalls = firewalls;
    this.json = json;
  }

  @Override
  @Transactional(readOnly = true)
  public Optional<List<FirewallRule>> find(UUID vmId) {
    return firewalls
        .findById(vmId)
        .map(row -> List.of(json.readValue(row.rules(), FirewallRule[].class)));
  }

  @Override
  public void save(UUID vmId, List<FirewallRule> rules) {
    var text = json.writeValueAsString(rules);
    if (firewalls.insertIfAbsent(vmId, text) == 0) {
      firewalls.findLockedByVmId(vmId).ifPresent(row -> row.rules(text));
    }
  }

  @Override
  public void saveIfAbsent(UUID vmId, List<FirewallRule> rules) {
    firewalls.insertIfAbsent(vmId, json.writeValueAsString(rules));
  }
}
