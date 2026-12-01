package io.github.kalpak44.workspacedai.vmmanager.vm;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

import io.github.kalpak44.workspacedai.vmmanager.secrets.VmLocalSecrets;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** The rules on their own: an in-memory store for Vault and one VM to keep secrets for. */
class VmSecretServiceTest {

  final VmRepository vms = new InMemoryVmRepository();
  final InMemorySecretStore store = new InMemorySecretStore();
  final VmSecretService service = new VmSecretService(vms, store);
  final UUID vm = UUID.randomUUID();

  @BeforeEach
  void vmWithItsKey() {
    vms.save(
        new Vm(
            vm,
            UUID.randomUUID(),
            UUID.randomUUID(),
            "cx23",
            1,
            VmStatus.PROVISIONING,
            null,
            null,
            Instant.EPOCH,
            null));
    service.init(vm, "sk-or-v1-test", Map.of("OPENROUTER_BASE_URL", "https://or", "PW", "x"));
  }

  @Test
  void deepSeekCredentialsAreManagedAndCannotBeOverridden() {
    for (var name : List.of("DEEPSEEK_API_KEY", "DEEPSEEK_BASE_URL")) {
      assertThatThrownBy(() -> service.add(vm, name, "override"))
          .isInstanceOf(SecretRefusedException.class);
      assertThatThrownBy(() -> service.remove(vm, name)).isInstanceOf(SecretRefusedException.class);
      assertThatThrownBy(() -> service.setSystemVariable(vm, name, "override"))
          .isInstanceOf(SecretRefusedException.class);
    }
  }

  @Test
  void chatGptSetupHasNoPlaceholderOrFallbackApiKey() {
    service.init(vm, null, Map.of("WORKSPACED_AI_PROVIDER", "openai-chatgpt"));
    assertThat(service.environment(vm))
        .containsEntry("WORKSPACED_AI_PROVIDER", "openai-chatgpt")
        .doesNotContainKeys("OPENAI_API_KEY", "OPENROUTER_API_KEY");
    var input = Map.<String, String>of();
    assertThatThrownBy(() -> service.init(vm, null, input))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void durableVersionedBindingNeverLogsOrMixesCredentials() {
    var bindings = new ProviderBindingService(store, vms);
    bindings.request(vm, 1, "openai", "inert-openai");
    var configuration = service.configuration(vm);
    assertThat(configuration.environment())
        .containsEntry("OPENAI_API_KEY", "inert-openai")
        .doesNotContainKey("OPENROUTER_API_KEY");
    assertThat(configuration.toString()).doesNotContain("inert-openai", "sk-or-v1-test");
    var recovered = new ProviderBindingService(store, vms);
    assertThat(recovered.receipt(vm).revision()).isEqualTo(1L);
    assertThat(recovered.ready(vm, 2L)).isFalse();
    assertThat(recovered.ready(vm, 1L)).isTrue();
    assertThatThrownBy(() -> service.replaceProviderKey(vm, "unversioned"))
        .isInstanceOf(SecretRefusedException.class);
  }

  @Test
  void replacesOnlyTheProviderKeyAndLeavesOrdinaryRoutesProtected() {
    service.add(vm, "GITHUB_TOKEN", "keep");
    service.replaceProviderKey(vm, "new-provider-key");
    assertThat(service.environment(vm))
        .containsEntry("OPENROUTER_API_KEY", "new-provider-key")
        .containsEntry("GITHUB_TOKEN", "keep")
        .containsEntry("PW", "x");
    assertThatThrownBy(() -> service.add(vm, "OPENROUTER_API_KEY", "bad"))
        .isInstanceOf(SecretRefusedException.class);
    assertThatThrownBy(() -> service.remove(vm, "OPENROUTER_API_KEY"))
        .isInstanceOf(SecretRefusedException.class);
    assertThatThrownBy(() -> service.replaceProviderKey(vm, " "))
        .isInstanceOf(SecretRefusedException.class);
    var unknownId = UUID.randomUUID();
    assertThatThrownBy(() -> service.replaceProviderKey(unknownId, "key"))
        .isInstanceOf(VmNotFoundException.class);
  }

  @Test
  void setsAndRemovesASystemVariableOverASecretOfTheSameName() {
    service.add(vm, "USER_TIMEZONE", "Mars/Olympus");

    service.setSystemVariable(vm, "USER_TIMEZONE", "Europe/Sofia");
    assertThat(service.environment(vm))
        .containsEntry("USER_TIMEZONE", "Europe/Sofia")
        .containsEntry("OPENROUTER_BASE_URL", "https://or");

    service.setSystemVariable(vm, "USER_TIMEZONE", null);
    assertThat(service.environment(vm)).containsEntry("USER_TIMEZONE", "Mars/Olympus");
  }

  @Test
  void refusesToSetTheKeyOrTheHarnessSettings() {
    assertThatThrownBy(() -> service.setSystemVariable(vm, "OPENROUTER_API_KEY", "sk"))
        .isInstanceOf(SecretRefusedException.class);
    assertThatThrownBy(() -> service.setSystemVariable(vm, "OPENCODE_PASSWORD", "pw"))
        .isInstanceOf(SecretRefusedException.class);
    var unknown = UUID.randomUUID();
    assertThatThrownBy(() -> service.setSystemVariable(unknown, "USER_TIMEZONE", "UTC"))
        .isInstanceOf(VmNotFoundException.class);
  }

  @Test
  void listsTheSystemSecretFirstThenTheRestByName() {
    service.add(vm, "ZED", "z");
    service.add(vm, "ALPHA", "a");

    assertThat(service.list(vm))
        .containsExactly(
            new VmSecret("OPENROUTER_API_KEY", true),
            new VmSecret("ALPHA", false),
            new VmSecret("ZED", false));
  }

  @Test
  void keepsTheValueAndAddsBesideTheKey() {
    assertThat(service.add(vm, "GITHUB_TOKEN", "ghp_x"))
        .isEqualTo(new VmSecret("GITHUB_TOKEN", false));

    assertThat(store.entries.get(vm))
        .containsEntry("GITHUB_TOKEN", "ghp_x")
        .containsEntry("OPENROUTER_API_KEY", "sk-or-v1-test");
  }

  @Test
  void refusesASecretItAlreadyHas() {
    service.add(vm, "GITHUB_TOKEN", "one");

    assertThatThrownBy(() -> service.add(vm, "GITHUB_TOKEN", "two"))
        .isInstanceOf(SecretRefusedException.class)
        .hasMessageContaining("already has");
    assertThat(store.entries.get(vm)).containsEntry("GITHUB_TOKEN", "one");
  }

  @Test
  void neverReplacesOrRemovesTheSystemSecret() {
    assertThatThrownBy(() -> service.add(vm, "OPENROUTER_API_KEY", "other"))
        .isInstanceOf(SecretRefusedException.class);
    assertThatThrownBy(() -> service.remove(vm, "OPENROUTER_API_KEY"))
        .isInstanceOf(SecretRefusedException.class);
    assertThat(store.entries.get(vm)).containsEntry("OPENROUTER_API_KEY", "sk-or-v1-test");
  }

  @Test
  void holdsFiftyBesidesTheKeyAndNoMore() {
    for (var i = 0; i < VmSecretService.MAX_SECRETS; i++) {
      service.add(vm, "S" + i, "v");
    }

    assertThatThrownBy(() -> service.add(vm, "ONE_MORE", "v"))
        .isInstanceOf(SecretRefusedException.class)
        .hasMessageContaining("at most 50");
    assertThat(service.list(vm)).hasSize(VmSecretService.MAX_SECRETS + 1);

    service.remove(vm, "S0");
    service.add(vm, "ONE_MORE", "v");
  }

  @Test
  void removesOnlyWhatItHas() {
    service.add(vm, "GITHUB_TOKEN", "ghp_x");

    service.remove(vm, "GITHUB_TOKEN");

    assertThat(store.entries.get(vm)).doesNotContainKey("GITHUB_TOKEN");
    assertThatThrownBy(() -> service.remove(vm, "GITHUB_TOKEN"))
        .isInstanceOf(SecretNotFoundException.class);
  }

  @Test
  void neverListsOrCountsTheSystemEnvironment() {
    assertThat(service.list(vm)).containsExactly(new VmSecret("OPENROUTER_API_KEY", true));
    assertThat(store.system.get(vm)).containsOnlyKeys("OPENROUTER_BASE_URL", "PW");
  }

  @Test
  void refusesASecretThatWouldShadowTheSystemEnvironment() {
    for (var name : new String[] {"OPENROUTER_BASE_URL", "PW", "OPENCODE_CONFIG"}) {
      assertThatThrownBy(() -> service.add(vm, name, "v"))
          .isInstanceOf(SecretRefusedException.class)
          .hasMessageContaining(name);
    }
    assertThat(store.entries.get(vm)).containsOnlyKeys("OPENROUTER_API_KEY");
  }

  @Test
  void handsTheHarnessEverythingWithTheSystemEnvironmentOnTop() {
    service.add(vm, "GITHUB_TOKEN", "ghp_x");
    store.entries.compute(
        vm,
        (_, current) -> {
          var next = new HashMap<>(current);
          next.put("OPENROUTER_BASE_URL", "from-the-user");
          return next;
        });

    // The API named its own password, so none is generated beside it.
    assertThat(service.environment(vm))
        .containsExactlyInAnyOrderEntriesOf(
            Map.of(
                "OPENROUTER_API_KEY", "sk-or-v1-test",
                "GITHUB_TOKEN", "ghp_x",
                "OPENROUTER_BASE_URL", "https://or",
                "PW", "x"));
  }

  @Test
  void givesAVmWithoutASystemEntryAPasswordOnceAndKeepsIt() {
    store.system.remove(vm);

    var first = service.environment(vm).get(VmSecretService.PASSWORD_VARIABLE);
    var second = service.environment(vm).get(VmSecretService.PASSWORD_VARIABLE);

    assertThat(first).matches("[A-Za-z0-9_-]{43}").isEqualTo(second);
    assertThat(store.system.get(vm)).containsExactly(Map.entry("OPENCODE_PASSWORD", first));
    assertThat(service.list(vm)).hasSize(1);
  }

  @Test
  void answersNotFoundForAnUnknownVm() {
    var other = UUID.randomUUID();
    assertThatThrownBy(() -> service.list(other)).isInstanceOf(VmNotFoundException.class);
    assertThatThrownBy(() -> service.add(other, "A", "v")).isInstanceOf(VmNotFoundException.class);
    assertThatThrownBy(() -> service.remove(other, "A")).isInstanceOf(VmNotFoundException.class);
    assertThatThrownBy(() -> service.environment(other)).isInstanceOf(VmNotFoundException.class);
    assertThat(store.entries).containsOnlyKeys(vm);
    assertThat(store.system).containsOnlyKeys(vm);
  }

  @Test
  void migratedHarnessOmitsUserSecretsAndBothPasswordNamesWithoutRegeneratingThem() {
    var local = mock(VmLocalSecrets.class);
    when(local.migrated(vm)).thenReturn(true);
    var migratedService =
        new VmSecretService(vms, store, new ProviderBindingService(store, vms), local);
    store.entries.put(
        vm, Map.of("OPENROUTER_API_KEY", "provider", "TOKEN", "retained-before-cleanup"));
    store.system.put(
        vm,
        Map.of(
            "OPENCODE_PASSWORD",
            "legacy",
            "OPENCODE_SERVER_PASSWORD",
            "alias",
            "USER_TIMEZONE",
            "UTC"));
    assertThat(migratedService.environment(vm))
        .containsExactlyInAnyOrderEntriesOf(
            Map.of("OPENROUTER_API_KEY", "provider", "USER_TIMEZONE", "UTC"));
    store.system.put(vm, Map.of());
    assertThat(migratedService.environment(vm))
        .containsExactlyEntriesOf(Map.of("OPENROUTER_API_KEY", "provider"));
    assertThat(store.system.get(vm)).isEmpty();
  }

  @Test
  void localSecretRoutesUseTheVmAndKeepLegacyVaultValuesUntilMigration() {
    var local = mock(VmLocalSecrets.class);
    when(local.enabled(vm)).thenReturn(true);
    var localService =
        new VmSecretService(vms, store, new ProviderBindingService(store, vms), local);
    when(local.list(vm)).thenReturn(List.of(new VmSecret("TOKEN", false)));
    assertThat(localService.list(vm)).containsExactly(new VmSecret("TOKEN", false));
    localService.add(vm, "TOKEN", "local");
    verify(local).put(vm, "TOKEN", "local");
    localService.remove(vm, "TOKEN");
    verify(local).remove(vm, "TOKEN");
    assertThat(store.entries.get(vm)).containsOnlyKeys("OPENROUTER_API_KEY");
    for (var name :
        List.of(
            "USER_TIMEZONE",
            "WORKSPACE_HOSTNAME",
            "WORKSPACE_IP",
            "OPENROUTER_BASE_URL",
            "OPENCODE_CONFIG")) {
      assertThatThrownBy(() -> localService.add(vm, name, "x"))
          .isInstanceOf(SecretRefusedException.class);
    }
    localService.deleteAll(vm);
    verify(local).delete(vm);
  }
}
