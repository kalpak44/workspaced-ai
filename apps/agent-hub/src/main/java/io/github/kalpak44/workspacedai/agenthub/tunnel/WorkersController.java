package io.github.kalpak44.workspacedai.agenthub.tunnel;

import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

/**
 * How many of a VM's workers are idle on this instance, which a peer asks before carrying a call
 * here. Guarded like the harness routes, with the API's token the peer passes on.
 */
@RestController
public class WorkersController {

  private final WorkerRegistry workers;

  public WorkersController(WorkerRegistry workers) {
    this.workers = workers;
  }

  @GetMapping("/internal/vms/{vmId}/workers")
  public Map<String, Integer> idle(@PathVariable String vmId) {
    UUID id;
    try {
      id = UUID.fromString(vmId);
    } catch (IllegalArgumentException _) {
      throw new TunnelException(HttpStatus.NOT_FOUND, "not a VM");
    }
    return Map.of("idle", workers.idle(id));
  }
}
