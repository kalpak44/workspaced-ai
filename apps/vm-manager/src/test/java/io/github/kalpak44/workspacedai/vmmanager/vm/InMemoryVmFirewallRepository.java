package io.github.kalpak44.workspacedai.vmmanager.vm;

import io.github.kalpak44.workspacedai.vmmanager.hetzner.FirewallRule;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** The rules kept in a map. Setting {@link #failure} makes every call throw it instead. */
class InMemoryVmFirewallRepository implements VmFirewallRepository {

  final Map<UUID, List<FirewallRule>> rules = new ConcurrentHashMap<>();
  volatile RuntimeException failure;

  @Override
  public Optional<List<FirewallRule>> find(UUID vmId) {
    fail();
    return Optional.ofNullable(rules.get(vmId));
  }

  @Override
  public void save(UUID vmId, List<FirewallRule> given) {
    fail();
    rules.put(vmId, List.copyOf(given));
  }

  @Override
  public void saveIfAbsent(UUID vmId, List<FirewallRule> given) {
    fail();
    rules.putIfAbsent(vmId, List.copyOf(given));
  }

  private void fail() {
    if (failure != null) {
      throw failure;
    }
  }
}
