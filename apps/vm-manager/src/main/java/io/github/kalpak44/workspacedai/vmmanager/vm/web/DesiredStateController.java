package io.github.kalpak44.workspacedai.vmmanager.vm.web;

import io.github.kalpak44.workspacedai.vmmanager.vm.DesiredState;
import io.github.kalpak44.workspacedai.vmmanager.vm.DesiredStateService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import java.util.Map;
import java.util.UUID;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Internal routes called only by the authenticated hub control path. */
@RestController
@RequestMapping("/vms/{id}/state")
class DesiredStateController {
  private final DesiredStateService states;

  DesiredStateController(DesiredStateService states) {
    this.states = states;
  }

  record Observation(
      @NotNull @Min(0) @Max(9007199254740991L) Long observedRevision,
      boolean hello,
      boolean selected) {}

  record Applied(
      @NotNull @Min(1) @Max(9007199254740991L) Long revision,
      @NotNull @Pattern(regexp = "ok|failed") String result) {}

  @PostMapping("/observe")
  DesiredState observe(@PathVariable UUID id, @Valid @RequestBody Observation report) {
    return states.observe(id, report.observedRevision(), report.hello(), report.selected());
  }

  @PostMapping("/applied")
  Object applied(@PathVariable UUID id, @Valid @RequestBody Applied report) {
    states.applied(id, report.revision(), report.result());
    return Map.of();
  }
}
