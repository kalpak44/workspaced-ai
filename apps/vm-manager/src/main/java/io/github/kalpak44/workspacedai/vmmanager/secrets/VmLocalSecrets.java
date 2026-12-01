package io.github.kalpak44.workspacedai.vmmanager.secrets;

import io.github.kalpak44.workspacedai.vmmanager.agent.HttpAgentHub;
import io.github.kalpak44.workspacedai.vmmanager.vm.SecretRefusedException;
import io.github.kalpak44.workspacedai.vmmanager.vm.SecretStore;
import io.github.kalpak44.workspacedai.vmmanager.vm.SecretStore.Entry;
import io.github.kalpak44.workspacedai.vmmanager.vm.VmSecret;
import io.github.kalpak44.workspacedai.vmmanager.vm.VmSecretService;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import org.springframework.stereotype.Service;

@Service
public class VmLocalSecrets {
  private final SecretsFeatures features;
  private final SecretOwnership ownership;
  private final HttpAgentHub hub;
  private final SecretStore vault;

  public VmLocalSecrets(
      SecretsFeatures features, SecretOwnership ownership, HttpAgentHub hub, SecretStore vault) {
    this.features = features;
    this.ownership = ownership;
    this.hub = hub;
    this.vault = vault;
  }

  public boolean enabled(UUID id) {
    return features.secretsV1() && ownership.known(id);
  }

  public boolean migrated(UUID id) {
    return enabled(id) && ownership.migrated(id);
  }

  public void delete(UUID id) {
    ownership.delete(id);
  }

  public Set<String> names(UUID id) {
    var names = new TreeSet<>(ownership.names(id));
    if (!ownership.migrated(id)) names.addAll(userSecrets(vault.read(id, Entry.SECRETS)).keySet());
    return Set.copyOf(names);
  }

  public List<VmSecret> list(UUID id) {
    return names(id).stream().sorted().map(n -> new VmSecret(n, false)).toList();
  }

  public void put(UUID id, String name, String value) {
    var token = ownership.acquire(id);
    try {
      var names = ownership.names(id);
      if (!names.contains(name) && names.size() >= VmSecretService.MAX_SECRETS)
        throw new SecretRefusedException("a VM holds at most 50 secrets; remove one first");
      hub.secret(id, "secrets.put", Map.of("name", name, "value", value));
      ownership.remember(id, token, name);
    } finally {
      ownership.release(id, token);
    }
  }

  public void remove(UUID id, String name) {
    var token = ownership.acquire(id);
    try {
      hub.secret(id, "secrets.delete", Map.of("name", name));
      ownership.forget(id, token, name);
      if (!ownership.migrated(id)) removeFromVault(id, name);
    } finally {
      ownership.release(id, token);
    }
  }

  private void removeFromVault(UUID id, String name) {
    vault.update(
        id,
        Entry.SECRETS,
        current -> {
          var next = new HashMap<>(current);
          next.remove(name);
          return next;
        });
  }

  public static Map<String, String> userSecrets(Map<String, String> stored) {
    var user = new HashMap<>(stored);
    user.remove(VmSecretService.SYSTEM_SECRET);
    return Map.copyOf(user);
  }
}
