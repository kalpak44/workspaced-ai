package io.github.kalpak44.workspacedai.api.events;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

import io.github.kalpak44.workspacedai.api.compute.ProvisionedVm;
import io.github.kalpak44.workspacedai.api.compute.VmManager;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class VmWorkspacesTest {
  @Test
  void sharesAShortSnapshotAndRefreshesItAfterFiveSeconds() {
    var manager = mock(VmManager.class);
    var connections = mock(VmConnections.class);
    var clock = mock(Clock.class);
    var now = Instant.parse("2026-12-01T10:00:00Z");
    when(clock.instant()).thenReturn(now);
    var vm = UUID.randomUUID();
    var workspace = UUID.randomUUID();
    when(manager.vms()).thenReturn(List.of(new ProvisionedVm(vm, workspace, "cx23", "READY")));
    var lookup = new VmWorkspaces(manager, connections, new EventFeatures(true), clock);
    assertThat(lookup.workspace(vm)).isEqualTo(workspace);
    assertThat(lookup.workspace(vm)).isEqualTo(workspace);
    verify(manager, times(1)).vms();
    when(clock.instant()).thenReturn(now.plusSeconds(5));
    assertThat(lookup.workspace(vm)).isEqualTo(workspace);
    verify(manager, times(2)).vms();
  }

  @Test
  void handoffFailsClosedWhenAnEventVmIsNotInTheSnapshot() {
    var manager = mock(VmManager.class);
    var connections = mock(VmConnections.class);
    when(manager.vms()).thenReturn(List.of());
    when(connections.eventVmIds()).thenReturn(Set.of(UUID.randomUUID()));
    var lookup = new VmWorkspaces(manager, connections, new EventFeatures(true), Clock.systemUTC());
    assertThatThrownBy(() -> lookup.polled(List.of(UUID.randomUUID())))
        .isInstanceOf(IllegalStateException.class);
  }

  @Test
  void disabledEventsLeaveTheLegacySelectionAlone() {
    var manager = mock(VmManager.class);
    var connections = mock(VmConnections.class);
    var selected = List.of(UUID.randomUUID());
    var lookup =
        new VmWorkspaces(manager, connections, new EventFeatures(false), Clock.systemUTC());
    assertThat(lookup.polled(selected)).isEqualTo(selected);
    verifyNoInteractions(manager, connections);
  }
}
