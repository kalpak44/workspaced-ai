package io.github.kalpak44.workspacedai.api.workspace;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

import io.github.kalpak44.workspacedai.api.compute.ProvisionedVm;
import io.github.kalpak44.workspacedai.api.compute.VmManager;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

@ExtendWith(OutputCaptureExtension.class)
class WorkspaceReadyTest {

  final VmManager vmManager = mock(VmManager.class);
  final ReadyWorkspaces readyWorkspaces = new ReadyWorkspaces(vmManager);

  @Test
  void intersectsTheSelectionWithReadyVmsWithoutDuplicateOrOrphanVisits() {
    var ready = UUID.randomUUID();
    var secondReady = UUID.randomUUID();
    var selected = new ArrayList<>(List.of(secondReady, ready, UUID.randomUUID()));
    var vms =
        new ArrayList<>(
            List.of(
                vm(ready, "READY"),
                vm(secondReady, "READY"),
                vm(ready, "READY"),
                vm(UUID.randomUUID(), "READY")));
    for (var status : new String[] {"STOPPED", "PROVISIONING", "RESTARTING", "FAILED", null}) {
      var id = UUID.randomUUID();
      selected.add(id);
      vms.add(vm(id, status));
    }
    when(vmManager.vms()).thenReturn(vms);

    assertThat(readyWorkspaces.filter(selected)).containsExactly(secondReady, ready);
    verify(vmManager).vms();
  }

  @Test
  void refreshesStatusEveryPassIncludingAnEmptySelection() {
    var workspace = UUID.randomUUID();
    when(vmManager.vms())
        .thenReturn(List.of(vm(workspace, "READY")), List.of(vm(workspace, "STOPPED")), List.of());

    assertThat(readyWorkspaces.filter(List.of(workspace))).containsExactly(workspace);
    assertThat(readyWorkspaces.filter(List.of(workspace))).isEmpty();
    assertThat(readyWorkspaces.filter(List.of())).isEmpty();
    verify(vmManager, times(3)).vms();
  }

  @Test
  void fallsBackAndWarnsOncePerPassWithoutLoggingIdentifiers(CapturedOutput output) {
    var selected = List.of(UUID.randomUUID(), UUID.randomUUID());
    when(vmManager.vms()).thenThrow(new IllegalStateException(selected.toString()));

    assertThat(readyWorkspaces.filter(selected)).containsExactlyElementsOf(selected);
    assertThat(output.getOut().lines().filter(line -> line.contains("WARN"))).hasSize(1);
    assertThat(readyWorkspaces.filter(selected)).containsExactlyElementsOf(selected);
    assertThat(output.getOut().lines().filter(line -> line.contains("WARN"))).hasSize(2);
    for (var id : selected) assertThat(output.getAll()).doesNotContain(id.toString());
    verify(vmManager, times(2)).vms();
  }

  private static ProvisionedVm vm(UUID workspaceId, String status) {
    return new ProvisionedVm(UUID.randomUUID(), workspaceId, "cx23", status);
  }
}
