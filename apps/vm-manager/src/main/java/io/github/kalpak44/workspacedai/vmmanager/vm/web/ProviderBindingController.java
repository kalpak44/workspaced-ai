package io.github.kalpak44.workspacedai.vmmanager.vm.web;

import io.github.kalpak44.workspacedai.vmmanager.vm.*;
import io.github.kalpak44.workspacedai.vmmanager.vm.ProviderBindingServiceReceipt;
import io.github.kalpak44.workspacedai.vmmanager.vm.Vm;
import jakarta.validation.Valid;
import java.util.Objects;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

/** Internal transport only; credentials are never returned in receipts or exception messages. */
@RestController
@RequestMapping("/vms/{id}")
public class ProviderBindingController {
  private final ProviderBindingService bindings;
  private final VmService vms;

  public ProviderBindingController(ProviderBindingService bindings, VmService vms) {
    this.bindings = bindings;
    this.vms = vms;
  }

  @GetMapping("/provider-binding")
  public ProviderBindingServiceReceipt get(@PathVariable UUID id) {
    return bindings.receipt(id);
  }

  @PutMapping("/provider-binding")
  public ResponseEntity<Void> put(
      @PathVariable UUID id, @Valid @RequestBody ProviderBindingControllerRequest body) {
    if (vms.get(id).status() == VmStatus.STOPPED)
      throw new ResponseStatusException(HttpStatus.CONFLICT, "The VM is stopped");
    bindings.request(id, body.revision(), body.provider(), body.key());
    if (!Objects.equals(bindings.receipt(id).readyRevision(), body.revision())) vms.restart(id);
    return ResponseEntity.accepted().build();
  }

  @PostMapping("/ready-binding")
  public ResponseEntity<Vm> ready(
      @PathVariable UUID id, @Valid @RequestBody ProviderBindingControllerReady body) {
    // A stale report is acknowledged but never promotes the VM or provider revision.
    return ResponseEntity.ok(bindings.ready(id, body.revision()) ? vms.ready(id) : vms.get(id));
  }
}
