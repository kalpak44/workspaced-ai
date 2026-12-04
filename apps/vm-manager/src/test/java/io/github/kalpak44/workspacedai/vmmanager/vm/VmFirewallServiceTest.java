package io.github.kalpak44.workspacedai.vmmanager.vm;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.kalpak44.workspacedai.vmmanager.MutableClock;
import io.github.kalpak44.workspacedai.vmmanager.hetzner.FakeHetznerClient;
import io.github.kalpak44.workspacedai.vmmanager.hetzner.Firewall;
import io.github.kalpak44.workspacedai.vmmanager.hetzner.FirewallRule;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

class VmFirewallServiceTest {

  final MutableClock clock = new MutableClock(Instant.parse("2026-11-14T10:00:00Z"));
  final FakeHetznerClient hetzner = new FakeHetznerClient();
  final VmRepository vms = new InMemoryVmRepository();
  final InMemorySecretStore secrets = new InMemorySecretStore();
  final InMemoryVmFirewallRepository firewalls = new InMemoryVmFirewallRepository();
  final InMemoryVmReportRepository reports = new InMemoryVmReportRepository();
  boolean inventoryLoaded = true;
  final VmFirewallService service =
      new VmFirewallService(
          vms,
          hetzner,
          () -> inventoryLoaded,
          clock,
          secrets,
          firewalls,
          reports,
          JsonMapper.builder().build());

  @Test
  void setsTheRulesOfTheVmsOwnFirewallOnly() {
    var vm = vm();
    var mine = service.create(vm.id(), vm.workspaceId());
    var other = vm();
    service.create(other.id(), other.workspaceId());

    service.setRules(vm.id(), List.of(rule("tcp", "443", List.of())));

    assertThat(hetzner.firewalls.get(mine).rules()).hasSize(1);
    assertThat(service.rules(other.id())).isEmpty();
  }

  @Test
  void refusesAVmThatDoesNotExist() {
    var unknown = UUID.randomUUID();

    assertThatThrownBy(() -> service.rules(unknown)).isInstanceOf(VmNotFoundException.class);
  }

  @Test
  void keepsTheRulesOfAVmWithNoFirewallOfItsOwnForItToApply() {
    var vm = vm().id();
    assertThat(service.rules(vm)).isEmpty();
    assertThat(service.hostRules(vm)).contains(List.of());

    var set = service.setRules(vm, List.of(rule("tcp", "443", List.of())));

    assertThat(service.rules(vm)).isEqualTo(set);
    assertThat(service.hostRules(vm)).contains(set);
    assertThat(hetzner.rulesSet).isEmpty();
    assertThat(secrets.firewall).doesNotContainKey(vm);
    // Read back from the database, as on another instance.
    var other =
        new VmFirewallService(
            vms,
            hetzner,
            () -> true,
            clock,
            secrets,
            firewalls,
            reports,
            JsonMapper.builder().build());
    assertThat(other.hostRules(vm)).contains(set);
  }

  @Test
  void copiesRulesKeptInVaultIntoTheDatabaseOnFirstRead() {
    var vm = vm().id();
    secrets.update(
        vm,
        SecretStore.Entry.FIREWALL,
        _ ->
            Map.of(
                VmFirewallService.RULES,
                "[{\"protocol\":\"tcp\",\"port\":\"443\","
                    + "\"sourceIps\":[\"0.0.0.0/0\",\"::/0\"],\"description\":\"web\"}]"));
    var expected = List.of(new FirewallRule("tcp", "443", VmFirewallService.ANYWHERE, "web"));

    assertThat(service.stored(vm)).contains(expected);
    assertThat(firewalls.rules).containsEntry(vm, expected);
    secrets.failure = new IllegalStateException("Vault is down");
    assertThat(service.hostRules(vm)).contains(expected);
  }

  @Test
  void prefersRulesInTheDatabaseOverOnesLeftInVault() {
    var vm = vm().id();
    secrets.update(
        vm,
        SecretStore.Entry.FIREWALL,
        _ ->
            Map.of(
                VmFirewallService.RULES,
                "[{\"protocol\":\"udp\",\"port\":\"53\",\"sourceIps\":[\"0.0.0.0/0\"]}]"));

    var set = service.setRules(vm, List.of(rule("tcp", "443", List.of())));

    assertThat(service.hostRules(vm)).contains(set);
  }

  @Test
  void leavesTheRulesOfAVmThatNeverHadAnyUnset() {
    var vm = vm().id();

    assertThat(service.stored(vm)).isEmpty();
    assertThat(firewalls.rules).doesNotContainKey(vm);
  }

  @Test
  void handsAVmNoRulesWhenTheyCannotBeReadSoItKeepsItsOwn() {
    var vm = vm().id();
    firewalls.failure = new IllegalStateException("the database is down");

    assertThat(service.hostRules(vm)).isEmpty();
  }

  @Test
  void handsAVmNoRulesWhenVaultCannotBeReadForOnesNotYetCopied() {
    var vm = vm().id();
    secrets.failure = new IllegalStateException("Vault is down");

    assertThat(service.hostRules(vm)).isEmpty();
  }

  @Test
  void putsVmsBehindASharedFirewallThatLetsEverythingInUntilItIsFull() {
    var first = service.sharedFirewallId();
    assertThat(service.sharedFirewallId()).isEqualTo(first);
    assertThat(hetzner.firewalls.get(first).rules()).isEqualTo(VmFirewallService.OPEN);

    var full = hetzner.firewalls.get(first);
    hetzner.firewalls.put(
        first,
        new Firewall(
            full.id(),
            full.name(),
            full.created(),
            full.labels(),
            full.rules(),
            VmFirewallService.SHARED_SERVERS));

    assertThat(service.sharedFirewallId()).isNotEqualTo(first);
  }

  @Test
  void letsInAnyoneWhenARuleNamesNoSource() {
    assertThat(VmFirewallService.validate(List.of(rule("udp", "53", null))).getFirst().sourceIps())
        .containsExactly("0.0.0.0/0", "::/0");
  }

  @Test
  void normalisesWhatItKeeps() {
    var rule =
        VmFirewallService.validate(
                List.of(
                    new FirewallRule(
                        " TCP ", " 8000-8100 ", List.of("192.0.2.7", "2001:db8::/32"), "  ")))
            .getFirst();

    assertThat(rule)
        .isEqualTo(
            new FirewallRule(
                "tcp", "8000-8100", List.of("192.0.2.7/32", "2001:db8:0:0:0:0:0:0/32"), null));
  }

  @Test
  void refusesWhatHetznerWould() {
    for (var rule :
        List.of(
            rule("sctp", "80", List.of()),
            rule("tcp", null, List.of()),
            rule("tcp", "0", List.of()),
            rule("tcp", "65536", List.of()),
            rule("tcp", "90-80", List.of()),
            rule("tcp", "80-80", List.of()),
            rule("tcp", "http", List.of()),
            rule("icmp", "80", List.of()),
            rule("tcp", "80", List.of("10.0.0.1/8")),
            rule("tcp", "80", List.of("10.0.0.0/33")),
            rule("tcp", "80", List.of("example.com")),
            rule("tcp", "80", List.of("10.0.0.0/x")),
            new FirewallRule("tcp", "80", List.of(), "x".repeat(256)))) {
      var one = List.of(rule);
      assertThatThrownBy(() -> VmFirewallService.validate(one))
          .as(rule.toString())
          .isInstanceOf(FirewallRuleRefusedException.class);
    }
  }

  @Test
  void capsTheRulesAndTheirSources() {
    var many = Collections.nCopies(51, rule("tcp", "80", List.of()));
    var sources = IntStream.range(0, 21).mapToObj(i -> "10.0.0." + i).toList();

    assertThatThrownBy(() -> VmFirewallService.validate(many))
        .isInstanceOf(FirewallRuleRefusedException.class);
    var wide = List.of(rule("tcp", "80", sources));
    assertThatThrownBy(() -> VmFirewallService.validate(wide))
        .isInstanceOf(FirewallRuleRefusedException.class);
  }

  @Test
  void deletesOnlyOldDetachedFirewallsWhoseVmIsGone() {
    var kept = vm();
    hetzner.firewalls.put(1L, firewall(1, kept.id().toString(), 0));
    hetzner.firewalls.put(2L, firewall(2, UUID.randomUUID().toString(), 0));
    hetzner.firewalls.put(3L, firewall(3, UUID.randomUUID().toString(), 1));
    hetzner.firewalls.put(4L, firewall(4, "not-a-uuid", 0));
    clock.advance(Duration.ofMinutes(11));
    hetzner.firewalls.put(
        5L,
        new Firewall(
            5, "vm-5", clock.instant(), labels(UUID.randomUUID().toString()), List.of(), 0));

    service.deleteOrphans();

    assertThat(hetzner.deletedFirewalls).containsExactly(2L);
  }

  @Test
  void rewritesEveryFirewallInUseOnceSoOldOnesGetTheOutboundRules() {
    var inUse = firewall(3, UUID.randomUUID().toString(), 1);
    hetzner.firewalls.put(3L, inUse);
    hetzner.firewalls.put(1L, firewall(1, vm().id().toString(), 0));

    service.deleteOrphans();
    service.deleteOrphans();

    assertThat(hetzner.rulesSet).containsExactly(3L);
    assertThat(hetzner.firewalls.get(3L).rules()).isEqualTo(inUse.rules());
  }

  @Test
  void deletesNothingBeforeTheInventoryIsLoaded() {
    inventoryLoaded = false;
    hetzner.firewalls.put(2L, firewall(2, UUID.randomUUID().toString(), 0));
    clock.advance(Duration.ofHours(1));

    service.deleteOrphans();

    assertThat(hetzner.deletedFirewalls).isEmpty();
  }

  @Test
  void confirmsOnlyMatchingFreshReportsAndExpiresThem() {
    var id = vm().id();
    var rules = service.setRules(id, List.of(rule("tcp", "443", List.of())));
    assertThat(service.applicationStatus(id)).isEqualTo("unknown");
    service.report(id, new FirewallReport("applied", rules));
    assertThat(service.applicationStatus(id)).isEqualTo("applied");
    service.setRules(id, List.of(rule("tcp", "80", List.of())));
    assertThat(service.applicationStatus(id)).isEqualTo("pending");
    var current = service.rules(id);
    service.report(id, new FirewallReport("failed", current));
    assertThat(service.applicationStatus(id)).isEqualTo("failed");
    service.report(id, new FirewallReport("applied", current));
    clock.advance(Duration.ofSeconds(91));
    assertThat(service.applicationStatus(id)).isEqualTo("unknown");
    service.report(id, new FirewallReport("applied", current));
    service.report(id, null);
    assertThat(service.applicationStatus(id)).isEqualTo("unknown");
  }

  @Test
  void ignoresMalformedFirewallReports() {
    var id = vm().id();
    service.report(id, new FirewallReport("applied", List.of(rule("invalid", "80", List.of()))));
    assertThat(service.applicationStatus(id)).isEqualTo("unknown");
    service.report(id, new FirewallReport("applied", Arrays.asList((FirewallRule) null)));
    assertThat(service.applicationStatus(id)).isEqualTo("unknown");
  }

  private Vm vm() {
    return vms.save(
        new Vm(
            UUID.randomUUID(),
            UUID.randomUUID(),
            UUID.randomUUID(),
            "cx23",
            1,
            VmStatus.READY,
            "203.0.113.1",
            null,
            clock.instant(),
            null));
  }

  private Firewall firewall(long id, String vmId, int servers) {
    return new Firewall(id, "vm-" + id, clock.instant(), labels(vmId), List.of(), servers);
  }

  private static Map<String, String> labels(String vmId) {
    return Map.of("managed-by", "workspaced-ai-vm-manager", "vm-id", vmId);
  }

  private static FirewallRule rule(String protocol, String port, List<String> sources) {
    return new FirewallRule(protocol, port, sources, null);
  }
}
