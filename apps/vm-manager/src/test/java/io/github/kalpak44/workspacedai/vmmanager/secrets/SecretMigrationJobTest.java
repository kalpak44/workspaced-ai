package io.github.kalpak44.workspacedai.vmmanager.secrets;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import io.github.kalpak44.workspacedai.vmmanager.agent.HttpAgentHub;
import io.github.kalpak44.workspacedai.vmmanager.vm.SecretStore;
import io.github.kalpak44.workspacedai.vmmanager.vm.SecretStore.Entry;
import io.github.kalpak44.workspacedai.vmmanager.vm.Vm;
import io.github.kalpak44.workspacedai.vmmanager.vm.VmRepository;
import io.github.kalpak44.workspacedai.vmmanager.vm.VmStatus;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.UnaryOperator;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

class SecretMigrationJobTest {
  final UUID vm = UUID.randomUUID();
  final UUID token = UUID.randomUUID();
  final SecretOwnership ownership = mock(SecretOwnership.class);
  final HttpAgentHub hub = mock(HttpAgentHub.class);
  final SecretStore vault = mock(SecretStore.class);
  final VmRepository vms = mock(VmRepository.class);
  final Map<Entry, Map<String, String>> entries = new HashMap<>();
  final Map<String, String> remote = new TreeMap<>();
  final Set<String> names = new TreeSet<>();
  final AtomicBoolean migrated = new AtomicBoolean();
  final JsonMapper json = JsonMapper.builder().build();
  final VmLocalSecrets local = new VmLocalSecrets(new SecretsFeatures(true), ownership, hub, vault);
  final SecretMigrationJob job =
      new SecretMigrationJob(new SecretsProperties(true), local, ownership, vms, vault, hub);
  boolean mismatch;

  @BeforeEach
  void setup() {
    entries.put(Entry.SECRETS, Map.of("OPENROUTER_API_KEY", "provider", "TOKEN", "å\nexact"));
    entries.put(
        Entry.SYSTEM,
        Map.of(
            "OPENCODE_PASSWORD",
            "password",
            "OPENCODE_SERVER_PASSWORD",
            "old-password",
            "USER_TIMEZONE",
            "UTC"));
    when(ownership.known(vm)).thenReturn(true);
    when(ownership.acquire(vm)).thenReturn(token);
    when(ownership.migrated(vm)).thenAnswer(_ -> migrated.get());
    when(ownership.names(vm)).thenAnswer(_ -> Set.copyOf(names));
    doAnswer(
            call -> {
              migrated.set(true);
              names.addAll(call.<Set<String>>getArgument(2));
              return null;
            })
        .when(ownership)
        .migrated(eq(vm), eq(token), anySet());
    when(vault.read(eq(vm), any()))
        .thenAnswer(call -> entries.getOrDefault(call.getArgument(1), Map.of()));
    when(vault.update(eq(vm), any(), any()))
        .thenAnswer(
            call -> {
              var entry = call.<Entry>getArgument(1);
              var next =
                  call.<UnaryOperator<Map<String, String>>>getArgument(2)
                      .apply(entries.getOrDefault(entry, Map.of()));
              entries.put(entry, Map.copyOf(next));
              return next;
            });
    when(hub.secret(eq(vm), anyString(), anyMap()))
        .thenAnswer(
            call -> {
              var type = call.<String>getArgument(1);
              var payload = call.<Map<String, String>>getArgument(2);
              if (type.equals("secrets.put")) remote.put(payload.get("name"), payload.get("value"));
              if (type.equals("secrets.delete")) remote.remove(payload.get("name"));
              var result = json.createObjectNode();
              if (type.equals("secrets.list")) {
                var listed = result.putArray("names");
                remote.forEach(
                    (name, value) ->
                        listed
                            .addObject()
                            .put("name", name)
                            .put(
                                "sha256",
                                mismatch ? "0".repeat(64) : SecretMigrationJob.sha256(value)));
              }
              return result;
            });
  }

  @Test
  void migratesExactUtf8ValuesAndRetainsProviderAndNonsecretEnvironment() {
    job.migrate(vm);
    assertThat(remote).containsExactlyEntriesOf(Map.of("TOKEN", "å\nexact"));
    assertThat(migrated).isTrue();
    assertThat(names).containsExactly("TOKEN");
    assertThat(entries.get(Entry.SECRETS))
        .containsExactlyEntriesOf(Map.of("OPENROUTER_API_KEY", "provider"));
    assertThat(entries.get(Entry.SYSTEM)).containsExactlyEntriesOf(Map.of("USER_TIMEZONE", "UTC"));
    verify(ownership).release(vm, token);
  }

  @Test
  void mismatchRetainsEveryVaultValueAndOwnership() {
    mismatch = true;
    job.migrate(vm);
    assertThat(migrated).isFalse();
    assertThat(entries.get(Entry.SECRETS)).containsEntry("TOKEN", "å\nexact");
    assertThat(entries.get(Entry.SYSTEM)).containsEntry("OPENCODE_PASSWORD", "password");
    verify(vault, never()).update(any(), any(), any());
    verify(ownership).release(vm, token);
  }

  @Test
  void unexpectedRemoteNamePreventsCleanup() {
    remote.put("EXTRA", "extra");
    job.migrate(vm);
    assertThat(migrated).isFalse();
    verify(vault, never()).update(any(), any(), any());
  }

  @Test
  void disconnectedVmDoesNotReadVaultAndReleasesLease() {
    when(hub.secret(vm, "secrets.list", Map.of()))
        .thenThrow(new IllegalStateException("disconnected"));
    assertThatThrownBy(() -> job.migrate(vm)).hasMessage("disconnected");
    verifyNoInteractions(vault);
    verify(ownership).release(vm, token);
  }

  @Test
  void skipsAFinishedVmWithoutTakingItsLease() {
    when(vms.findAll()).thenReturn(List.of(vmRecord()));
    job.run();
    job.run();
    verify(ownership, times(1)).acquire(vm);
    verify(hub, times(2)).secret(eq(vm), eq("secrets.list"), anyMap());
    assertThat(job.done(vm)).isTrue();
  }

  @Test
  void retriesTheCleanupOfAMigratedVmThatStillHasVaultValues() {
    migrated.set(true);
    names.add("TOKEN");
    remote.put("TOKEN", "å\nexact");
    when(vms.findAll()).thenReturn(List.of(vmRecord()));
    assertThat(job.done(vm)).isFalse();
    job.run();
    assertThat(entries.get(Entry.SYSTEM)).doesNotContainKey("OPENCODE_PASSWORD");
    assertThat(job.done(vm)).isTrue();
  }

  Vm vmRecord() {
    return new Vm(
        vm,
        UUID.randomUUID(),
        UUID.randomUUID(),
        "cx23",
        7,
        VmStatus.READY,
        null,
        null,
        Instant.EPOCH,
        null);
  }

  @Test
  void cleanupRetryDoesNotOverwriteNewLocalValues() {
    migrated.set(true);
    names.add("TOKEN");
    remote.put("TOKEN", "newer");
    job.migrate(vm);
    assertThat(remote).containsEntry("TOKEN", "newer");
    verify(hub, never()).secret(eq(vm), eq("secrets.put"), anyMap());
    assertThat(entries.get(Entry.SYSTEM)).doesNotContainKey("OPENCODE_PASSWORD");
  }

  @Test
  void includesNewAcknowledgedSecretsAndDoesNotOverwriteThem() {
    names.add("NEW_TOKEN");
    remote.put("NEW_TOKEN", "new");
    job.migrate(vm);
    assertThat(migrated).isTrue();
    assertThat(names).containsExactly("NEW_TOKEN", "TOKEN");
    assertThat(remote).containsEntry("NEW_TOKEN", "new");
  }

  @Test
  void refusesCleanupWhenAcknowledgedSecretIsMissing() {
    names.add("MISSING");
    job.migrate(vm);
    assertThat(migrated).isFalse();
    verify(vault, never()).update(any(), any(), any());
  }

  @Test
  void localWritesAreAcknowledgedBeforeNamesAndRetainVaultUntilMigration() {
    local.put(vm, "NEW_TOKEN", "new");
    assertThat(remote).containsEntry("NEW_TOKEN", "new");
    var order = inOrder(hub, ownership);
    order.verify(ownership).acquire(vm);
    order.verify(ownership).names(vm);
    order.verify(hub).secret(vm, "secrets.put", Map.of("name", "NEW_TOKEN", "value", "new"));
    order.verify(ownership).remember(vm, token, "NEW_TOKEN");
    order.verify(ownership).release(vm, token);
    verifyNoInteractions(vault);
  }

  @Test
  void localDeleteRemovesRetainedVaultValueAndIsIdempotent() {
    remote.put("TOKEN", "å\nexact");
    local.remove(vm, "TOKEN");
    local.remove(vm, "TOKEN");
    assertThat(remote).isEmpty();
    assertThat(entries.get(Entry.SECRETS)).doesNotContainKey("TOKEN");
    verify(ownership, times(2)).forget(vm, token, "TOKEN");
  }

  @Test
  void migratedNamesAndDeletesDoNotNeedVault() {
    migrated.set(true);
    names.add("NEW_TOKEN");
    assertThat(local.names(vm)).containsExactly("NEW_TOKEN");
    assertThat(local.list(vm)).extracting(s -> s.name()).containsExactly("NEW_TOKEN");
    local.remove(vm, "NEW_TOKEN");
    verifyNoInteractions(vault);
  }

  @Test
  void localLimitAndHubFailureKeepMetadataUnchanged() {
    for (int i = 0; i < 50; i++) names.add("KEY_" + i);
    assertThatThrownBy(() -> local.put(vm, "ONE_MORE", "x")).hasMessageContaining("at most 50");
    verify(hub, never()).secret(eq(vm), eq("secrets.put"), anyMap());
    names.clear();
    when(hub.secret(eq(vm), eq("secrets.put"), anyMap()))
        .thenThrow(new IllegalStateException("offline"));
    assertThatThrownBy(() -> local.put(vm, "NEW_TOKEN", "x")).hasMessage("offline");
    verify(ownership, never()).remember(any(), any(), any());
  }

  @Test
  void flagsDefaultToLegacyAndMigrationIsExplicitlyOptIn() {
    var disabled = new VmLocalSecrets(new SecretsFeatures(false), ownership, hub, vault);
    assertThat(disabled.enabled(vm)).isFalse();
    new SecretMigrationJob(new SecretsProperties(false), local, ownership, vms, vault, hub).run();
    verifyNoInteractions(vms);
  }
}
