package io.github.kalpak44.workspacedai.agenthub.vmmanager;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;

class VmManagerClientTest {

  @Test
  void aManagerWithoutTheVersionedRouteStillReceivesTheLegacyReadyReport() {
    List<UUID> ready = new CopyOnWriteArrayList<>();
    var legacy = legacy(ready);
    var vm = UUID.randomUUID();

    legacy.ready(vm, 7L);

    assertThat(ready).containsExactly(vm);
  }

  @Test
  void aManagerWithoutTheProgressRouteIgnoresTheStep() {
    var legacy = legacy(new CopyOnWriteArrayList<>());

    assertThatCode(() -> legacy.progress(UUID.randomUUID(), "HARNESS_INSTALL"))
        .doesNotThrowAnyException();
  }

  private static VmManagerClient legacy(List<UUID> ready) {
    return new VmManagerClient() {
      @Override
      public void ready(UUID vmId) {
        ready.add(vmId);
      }

      @Override
      public Heartbeat heartbeat(UUID vmId, VmMemory memory) {
        throw new UnsupportedOperationException();
      }

      @Override
      public byte[] harness(UUID vmId) {
        throw new UnsupportedOperationException();
      }
    };
  }
}
