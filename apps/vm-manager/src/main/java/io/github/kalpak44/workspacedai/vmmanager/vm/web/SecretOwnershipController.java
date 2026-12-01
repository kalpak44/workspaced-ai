package io.github.kalpak44.workspacedai.vmmanager.vm.web;

import io.github.kalpak44.workspacedai.vmmanager.secrets.SecretOwnership;
import io.github.kalpak44.workspacedai.vmmanager.vm.VmNotFoundException;
import io.github.kalpak44.workspacedai.vmmanager.vm.VmRepository;
import java.util.Map;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Internal routes for the API and the hub's authenticated capability negotiation. */
@RestController
@RequestMapping("/vms/{id}/secret-ownership")
class SecretOwnershipController {
  private final SecretOwnership ownership;
  private final VmRepository vms;

  SecretOwnershipController(SecretOwnership ownership, VmRepository vms) {
    this.ownership = ownership;
    this.vms = vms;
  }

  @GetMapping
  SecretOwnership.Status status(@PathVariable UUID id) {
    requireVm(id);
    return ownership.status(id);
  }

  @PostMapping("/capability")
  Object capability(@PathVariable UUID id) {
    requireVm(id);
    ownership.rememberCapability(id);
    return Map.of();
  }

  private void requireVm(UUID id) {
    if (vms.findById(id).isEmpty()) throw new VmNotFoundException(id);
  }
}
