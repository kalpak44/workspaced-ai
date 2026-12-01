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
    var lookup = new VmWorkspaces(manager, connections, new EventFeatures(true, false), clock);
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
    var lookup =
        new VmWorkspaces(manager, connections, new EventFeatures(true, false), Clock.systemUTC());
    assertThatThrownBy(() -> lookup.polled(List.of(UUID.randomUUID())))
        .isInstanceOf(IllegalStateException.class);
  }

  @Test
  void harnessSweepSelectionRequiresBothFlagsAndRecoversOnMissingMetadata() {
    var manager = mock(VmManager.class);
    var connections = mock(VmConnections.class);
    for (var features : List.of(new EventFeatures(false, true), new EventFeatures(true, false))) {
      var disabled = new VmWorkspaces(manager, connections, features, Clock.systemUTC());
      assertThat(disabled.harnessEvents()).isEmpty();
    }
    verifyNoInteractions(manager, connections);
    var vm = UUID.randomUUID();
    var workspace = UUID.randomUUID();
    when(connections.harnessEventVmIds()).thenReturn(Set.of(vm));
    when(manager.vms()).thenReturn(List.of(new ProvisionedVm(vm, workspace, "cx23", "READY")));
    var enabled =
        new VmWorkspaces(manager, connections, new EventFeatures(true, true), Clock.systemUTC());
    assertThat(enabled.harnessEvents()).containsExactly(workspace);
    when(connections.harnessEventVmIds())
        .thenThrow(new IllegalStateException("registry unavailable"));
    assertThat(enabled.harnessEvents()).isEmpty();
    doReturn(Set.of(UUID.randomUUID())).when(connections).harnessEventVmIds();
    assertThat(enabled.harnessEvents()).isEmpty();
  }

  @Test
  void disabledEventsLeaveTheLegacySelectionAlone() {
    var manager = mock(VmManager.class);
    var connections = mock(VmConnections.class);
    var selected = List.of(UUID.randomUUID());
    var lookup =
        new VmWorkspaces(manager, connections, new EventFeatures(false, false), Clock.systemUTC());
    assertThat(lookup.polled(selected)).isEqualTo(selected);
    verifyNoInteractions(manager, connections);
  }
}
