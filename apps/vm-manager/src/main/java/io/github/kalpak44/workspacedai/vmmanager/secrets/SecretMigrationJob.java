package io.github.kalpak44.workspacedai.vmmanager.secrets;

import io.github.kalpak44.workspacedai.vmmanager.agent.HttpAgentHub;
import io.github.kalpak44.workspacedai.vmmanager.vm.SecretStore;
import io.github.kalpak44.workspacedai.vmmanager.vm.SecretStore.Entry;
import io.github.kalpak44.workspacedai.vmmanager.vm.VmRepository;
import io.github.kalpak44.workspacedai.vmmanager.vm.VmSecretService;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class SecretMigrationJob {
  private static final Logger LOG = LoggerFactory.getLogger(SecretMigrationJob.class);
  private final SecretsProperties properties;
  private final VmLocalSecrets local;
  private final SecretOwnership ownership;
  private final VmRepository vms;
  private final SecretStore vault;
  private final HttpAgentHub hub;

  public SecretMigrationJob(
      SecretsProperties properties,
      VmLocalSecrets local,
      SecretOwnership ownership,
      VmRepository vms,
      SecretStore vault,
      HttpAgentHub hub) {
    this.properties = properties;
    this.local = local;
    this.ownership = ownership;
    this.vms = vms;
    this.vault = vault;
    this.hub = hub;
  }

  @Scheduled(fixedDelay = 60000)
  @SchedulerLock(name = "secrets-migration", lockAtMostFor = "PT15M")
  public void run() {
    if (!properties.migrate()) return;
    for (var vm : vms.findAll()) {
      if (!local.enabled(vm.id())) continue;
      try {
        if (!done(vm.id())) migrate(vm.id());
      } catch (RuntimeException e) {
        LOG.warn(
            "Secrets migration deferred for VM {} ({})", vm.id(), e.getClass().getSimpleName());
      }
    }
  }

  // A finished VM is skipped without its lease, which would otherwise refuse the user's own secret
  // writes; one whose cleanup a crash interrupted still has Vault values and is retried.
  boolean done(UUID id) {
    if (!ownership.migrated(id)) return false;
    var system = vault.read(id, Entry.SYSTEM);
    return VmLocalSecrets.userSecrets(vault.read(id, Entry.SECRETS)).isEmpty()
        && !system.containsKey(VmSecretService.PASSWORD_VARIABLE)
        && !system.containsKey("OPENCODE_SERVER_PASSWORD");
  }

  void migrate(UUID id) {
    var token = ownership.acquire(id);
    try {
      // Check connectivity before reading Vault, including retries of completed migrations.
      hub.secret(id, "secrets.list", Map.of());
      if (!ownership.migrated(id) && !copyAndVerify(id, token)) return;
      cleanup(id);
      LOG.info("Secrets migration completed for VM {}", id);
    } finally {
      ownership.release(id, token);
    }
  }

  private boolean copyAndVerify(UUID id, UUID token) {
    var snapshot = VmLocalSecrets.userSecrets(vault.read(id, Entry.SECRETS));
    var localNames = ownership.names(id);
    for (var entry : snapshot.entrySet()) {
      if (!localNames.contains(entry.getKey()))
        hub.secret(id, "secrets.put", Map.of("name", entry.getKey(), "value", entry.getValue()));
    }
    var actual = new TreeMap<String, String>();
    for (var entry : hub.secret(id, "secrets.list", Map.of()).path("names"))
      actual.put(entry.path("name").asText(), entry.path("sha256").asText());
    var expected = new TreeMap<String, String>();
    snapshot.forEach((name, value) -> expected.put(name, sha256(value)));
    // New writes already live on the VM. Include their hashes in the exact-name comparison.
    for (var name : localNames)
      if (actual.containsKey(name)) expected.putIfAbsent(name, actual.get(name));
    if (!expected.equals(actual) || !expected.keySet().containsAll(localNames)) {
      LOG.error("ALERT: secrets migration hash mismatch for VM {}; Vault retained", id);
      return false;
    }
    if (!snapshot.equals(VmLocalSecrets.userSecrets(vault.read(id, Entry.SECRETS)))) {
      LOG.error("ALERT: secrets migration source changed for VM {}; Vault retained", id);
      return false;
    }
    // Persist ownership before cleanup so a crash cannot regenerate a central password.
    ownership.migrated(id, token, expected.keySet());
    return true;
  }

  private void cleanup(UUID id) {
    vault.update(
        id,
        Entry.SECRETS,
        current -> {
          var retained = new HashMap<>(current);
          retained.keySet().removeIf(name -> !name.equals(VmSecretService.SYSTEM_SECRET));
          return retained;
        });
    vault.update(
        id,
        Entry.SYSTEM,
        current -> {
          var retained = new HashMap<>(current);
          retained.remove(VmSecretService.PASSWORD_VARIABLE);
          retained.remove("OPENCODE_SERVER_PASSWORD");
          return retained;
        });
  }

  static String sha256(String value) {
    try {
      return HexFormat.of()
          .formatHex(
              MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 unavailable", e);
    }
  }
}
