package io.github.kalpak44.workspacedai.vmmanager.vm;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.kalpak44.workspacedai.vmmanager.TestDatabase;
import io.github.kalpak44.workspacedai.vmmanager.hetzner.FirewallRule;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Import;
import org.springframework.context.event.EventListener;

/** The stores, the create lock and the event channel against a real PostgreSQL. */
@SpringBootTest(properties = "workspaced.vm.create-lock-wait=500ms")
@Import({TestDatabase.class, PersistenceTest.Received.class})
class PersistenceTest {

  // PostgreSQL keeps microseconds, so a value read back only equals one that had no more.
  static final Instant NOW = Instant.now().truncatedTo(ChronoUnit.MICROS);

  @Autowired VmRepository vms;
  @Autowired VmReportRepository reports;
  @Autowired VmFirewallRepository firewalls;
  @Autowired WorkspaceLock lock;
  @Autowired ApplicationEventPublisher events;
  @Autowired Received received;

  Vm vm(UUID workspaceId, Instant createdAt) {
    return new Vm(
        UUID.randomUUID(),
        workspaceId,
        UUID.randomUUID(),
        "cx23",
        7,
        VmStatus.PROVISIONING,
        "203.0.113.7",
        null,
        createdAt,
        null);
  }

  @Test
  void keepsVmsOldestFirstAndChangesThemInPlace() {
    var workspace = UUID.randomUUID();
    var newer = vms.save(vm(workspace, NOW.plusSeconds(1)));
    var older = vms.save(vm(workspace, NOW));

    assertThat(vms.findByWorkspaceId(workspace)).containsExactly(older, newer);
    assertThat(vms.update(older.id(), vm -> vm.seen(VmStatus.READY, NOW)))
        .contains(older.seen(VmStatus.READY, NOW));
    assertThat(vms.findById(older.id())).contains(older.seen(VmStatus.READY, NOW));
    assertThat(vms.update(UUID.randomUUID(), vm -> vm)).isEmpty();
  }

  @Test
  void insertsOnlyAVmItDoesNotHaveAndDeletesItsReportsWithIt() {
    var vm = vms.save(vm(UUID.randomUUID(), NOW));
    reports.saveMemory(vm.id(), new VmMemory(4096, 1024, NOW));

    assertThat(vms.insertIfAbsent(vm.withStatus(VmStatus.STOPPED))).isFalse();
    assertThat(vms.findById(vm.id())).contains(vm);
    assertThat(vms.deleteById(vm.id())).isTrue();
    assertThat(vms.deleteById(vm.id())).isFalse();
    assertThat(reports.memory(vm.id())).isEmpty();
    assertThat(vms.insertIfAbsent(vm)).isTrue();
  }

  @Test
  void keepsEachKindOfReportApart() {
    var vm = vms.save(vm(UUID.randomUUID(), NOW));
    var supervisor = new SupervisorReport("1.2.0", "1.2.0", "current", NOW, null);
    var rules = List.of(new FirewallRule("tcp", "443", List.of("0.0.0.0/0", "::/0"), "web"));

    reports.saveSupervisor(vm.id(), supervisor);
    reports.saveMemory(vm.id(), new VmMemory(4096, 1024, NOW));
    reports.saveFirewall(vm.id(), new FirewallReport("applied", rules), NOW);

    assertThat(reports.supervisors()).containsEntry(vm.id(), supervisor);
    assertThat(reports.memory(vm.id())).contains(new VmMemory(4096, 1024, NOW));
    assertThat(reports.firewall(vm.id()))
        .contains(new VmFirewallServiceConfirmation(new FirewallReport("applied", rules), NOW));
    reports.clearFirewall(vm.id());
    assertThat(reports.firewall(vm.id())).isEmpty();
    assertThat(reports.memory(vm.id())).isPresent();
  }

  @Test
  void keepsAVmsFirewallRulesUntilTheVmIsDeleted() {
    var vm = vms.save(vm(UUID.randomUUID(), NOW));
    var web = List.of(new FirewallRule("tcp", "443", List.of("0.0.0.0/0", "::/0"), "web"));
    var dns = List.of(new FirewallRule("udp", "53", List.of("10.0.0.0/8"), null));
    assertThat(firewalls.find(vm.id())).isEmpty();

    firewalls.saveIfAbsent(vm.id(), web);
    firewalls.saveIfAbsent(vm.id(), dns);
    assertThat(firewalls.find(vm.id())).contains(web);
    firewalls.save(vm.id(), dns);
    assertThat(firewalls.find(vm.id())).contains(dns);

    vms.deleteById(vm.id());
    assertThat(firewalls.find(vm.id())).isEmpty();
    firewalls.save(vm.id(), web);
    assertThat(firewalls.find(vm.id())).isEmpty();
  }

  @Test
  void keepsTheFirstTimeAVmWasSeenRestartingUntilCleared() {
    var vm = vms.save(vm(UUID.randomUUID(), NOW));

    assertThat(reports.restarting(vm.id(), NOW)).isEqualTo(NOW);
    assertThat(reports.restarting(vm.id(), NOW.plusSeconds(60))).isEqualTo(NOW);
    assertThat(reports.restartingSince()).containsEntry(vm.id(), NOW);
    reports.clearRestarting(vm.id());
    assertThat(reports.restartingSince()).doesNotContainKey(vm.id());
  }

  @Test
  void dropsAReportForAVmThatIsGone() {
    var gone = UUID.randomUUID();

    reports.saveMemory(gone, new VmMemory(4096, 1024, NOW));

    assertThat(reports.memory(gone)).isEmpty();
  }

  @Test
  void runsOneActionAtATimeForAWorkspace() throws Exception {
    var workspace = UUID.randomUUID();
    var holding = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var second = new CountDownLatch(1);
    var first =
        Thread.ofVirtual()
            .start(
                () ->
                    lock.call(
                        workspace,
                        () -> {
                          holding.countDown();
                          await(release);
                          return null;
                        }));
    assertThat(holding.await(10, TimeUnit.SECONDS)).isTrue();
    var waiting =
        Thread.ofVirtual()
            .start(
                () ->
                    lock.call(
                        workspace,
                        () -> {
                          second.countDown();
                          return null;
                        }));
    // Another workspace is not held up by the first one's lock.
    assertThat(lock.call(UUID.randomUUID(), () -> "free")).isEqualTo("free");

    // Released well inside the wait, so the second takes its turn instead of giving up.
    assertThat(second.await(150, TimeUnit.MILLISECONDS)).isFalse();
    release.countDown();
    assertThat(second.await(10, TimeUnit.SECONDS)).isTrue();
    first.join();
    waiting.join();
  }

  @Test
  void givesUpWaitingForAWorkspaceHeldTooLong() throws Exception {
    var workspace = UUID.randomUUID();
    var holding = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var first =
        Thread.ofVirtual()
            .start(
                () ->
                    lock.call(
                        workspace,
                        () -> {
                          holding.countDown();
                          await(release);
                          return null;
                        }));
    assertThat(holding.await(10, TimeUnit.SECONDS)).isTrue();

    assertThatThrownBy(() -> lock.call(workspace, () -> "late"))
        .isInstanceOf(WorkspaceBusyException.class);
    release.countDown();
    first.join();
    assertThat(lock.call(workspace, () -> "free again")).isEqualTo("free again");
  }

  @Test
  void carriesEachEventToEveryInstanceAsCommitted() throws Exception {
    var vm = vms.save(vm(UUID.randomUUID(), NOW));
    received.events.clear();

    events.publishEvent(new VmEvent.Changed(vm.withStatus(VmStatus.READY)));
    events.publishEvent(new VmEvent.Deleted(vm.id()));

    // The notice names the VM, and the receiver reads what was committed.
    assertThat(received.events.poll(10, TimeUnit.SECONDS))
        .isEqualTo(new VmEventReceived(new VmEvent.Changed(vm)));
    assertThat(received.events.poll(10, TimeUnit.SECONDS))
        .isEqualTo(new VmEventReceived(new VmEvent.Deleted(vm.id())));
  }

  static void await(CountDownLatch latch) {
    try {
      latch.await(10, TimeUnit.SECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  @TestConfiguration(proxyBeanMethods = false)
  static class Received {

    final BlockingQueue<VmEventReceived> events = new LinkedBlockingQueue<>();

    @EventListener
    void on(VmEventReceived event) {
      events.add(event);
    }
  }
}
