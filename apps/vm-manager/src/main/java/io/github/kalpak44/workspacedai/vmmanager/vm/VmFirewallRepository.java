package io.github.kalpak44.workspacedai.vmmanager.vm;

import io.github.kalpak44.workspacedai.vmmanager.hetzner.FirewallRule;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * The inbound rules each VM that filters its own traffic is to apply, shared by every instance. A
 * VM's rules go when the VM does.
 *
 * @see JpaVmFirewallRepository
 */
public interface VmFirewallRepository {

  /** Empty when none were ever set. */
  Optional<List<FirewallRule>> find(UUID vmId);

  void save(UUID vmId, List<FirewallRule> rules);

  /** Saves them only when the VM has none saved, so a newer write is never overwritten. */
  void saveIfAbsent(UUID vmId, List<FirewallRule> rules);
}
