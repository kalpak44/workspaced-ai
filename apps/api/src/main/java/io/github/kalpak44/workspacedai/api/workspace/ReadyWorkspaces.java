package io.github.kalpak44.workspacedai.api.workspace;

import io.github.kalpak44.workspacedai.api.compute.ProvisionedVm;
import io.github.kalpak44.workspacedai.api.compute.VmManager;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/** Limits one job pass to ready VMs, retaining its selection when the VM manager is unavailable. */
@Component
public class ReadyWorkspaces {

  private static final Logger LOG = LoggerFactory.getLogger(ReadyWorkspaces.class);

  private final VmManager vmManager;

  public ReadyWorkspaces(VmManager vmManager) {
    this.vmManager = vmManager;
  }

  public List<UUID> filter(List<UUID> selected) {
    List<ProvisionedVm> vms;
    try {
      vms = vmManager.vms();
    } catch (RuntimeException e) {
      LOG.warn("Could not list VMs; checking all selected workspaces this pass");
      return selected;
    }
    var ready =
        vms.stream()
            .filter(vm -> "READY".equals(vm.status()))
            .map(ProvisionedVm::workspaceId)
            .collect(Collectors.toSet());
    return selected.stream().filter(ready::contains).toList();
  }
}
