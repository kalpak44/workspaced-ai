package io.github.kalpak44.workspacedai.vmmanager.vm.web;

import io.github.kalpak44.workspacedai.vmmanager.vm.VmService;
import io.github.kalpak44.workspacedai.vmmanager.vm.VmStartupStep;
import io.github.kalpak44.workspacedai.vmmanager.vm.web.dto.StartupProgressDto;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** Relayed by the agent hub, which answers the VM only once this answers 200. */
@Tag(name = "VMs")
@RestController
public class VmProgressController {

  private final VmService service;

  public VmProgressController(VmService service) {
    this.service = service;
  }

  @Operation(
      operationId = "reportVmProgress",
      summary = "Report a VM's startup step",
      description =
          "While the VM is not ready, the step its supervisor is at, shown on the workspace's"
              + " loading page. Ignored once it is ready or stopped, and for an unknown step.")
  @PostMapping("/vms/{id}/progress")
  public ResponseEntity<Void> progress(
      @PathVariable UUID id, @Valid @RequestBody StartupProgressDto body) {
    VmStartupStep.parse(body.step()).ifPresent(step -> service.progress(id, step));
    return ResponseEntity.ok().build();
  }
}
