package io.github.kalpak44.workspacedai.api.auth;

import io.github.kalpak44.workspacedai.api.provider.OpenRouterKeyMetrics;
import jakarta.validation.Valid;
import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class AiConnectorController {
  public record Create(
      @NotBlank @Size(max = 100) String name,
      @NotBlank String provider,
      @NotBlank @Size(max = 1000) String apiKey,
      @NotNull @AssertTrue(message = "Acknowledge the third-party AI notice")
          Boolean providerNoticeAccepted) {}

  public record Acknowledgement(@NotNull @AssertTrue Boolean accepted) {}

  public record Selection(@NotNull UUID connectorId) {}

  private final AiUsage usage;
  private final AiConnectorService service;
  private final WorkspaceAiCredits credits;

  public AiConnectorController(
      AiConnectorService service, WorkspaceAiCredits credits, AiUsage usage) {
    this.usage = usage;
    this.service = service;
    this.credits = credits;
  }

  @GetMapping("/ai-usage")
  public ResponseEntity<List<AiUsage.Total>> usage() {
    return ResponseEntity.ok()
        .cacheControl(org.springframework.http.CacheControl.noStore())
        .body(usage.totals(CurrentUser.id()));
  }

  @GetMapping("/ai-connectors")
  public List<AiConnectorService.Connector> list() {
    return service.list();
  }

  @PostMapping("/ai-connectors")
  @ResponseStatus(HttpStatus.CREATED)
  public AiConnectorService.Connector create(@Valid @RequestBody Create request) {
    return service.create(request.name().strip(), request.provider(), request.apiKey().strip());
  }

  @PostMapping("/ai-connectors/{id}/acknowledgement")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void acknowledge(@PathVariable UUID id, @Valid @RequestBody Acknowledgement request) {
    service.acknowledge(id);
  }

  @GetMapping("/ai-connectors/{id}/metrics")
  public ResponseEntity<OpenRouterKeyMetrics> metrics(@PathVariable UUID id) {
    return ResponseEntity.ok()
        .cacheControl(org.springframework.http.CacheControl.noStore())
        .body(service.metrics(id));
  }

  @DeleteMapping("/ai-connectors/{id}")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void delete(@PathVariable UUID id) {
    service.delete(id);
  }

  @io.swagger.v3.oas.annotations.Operation(
      summary = "Read workspace AI credit availability",
      description =
          "Available to all workspace members. Remaining USD is null when unavailable or unlimited. Includes percentage remaining when a positive allowance is reported. Trial connectors warn below 20% in every workspace. Other demo low warnings are hidden; exhausted credits are always reported. No connector secrets or identifiers are returned.")
  @GetMapping("/workspaces/{id}/ai-credits")
  public ResponseEntity<WorkspaceAiCredits.Status> credits(@PathVariable UUID id) {
    return ResponseEntity.ok()
        .cacheControl(org.springframework.http.CacheControl.noStore())
        .body(credits.status(id, CurrentUser.id()));
  }

  @GetMapping("/workspaces/{id}/ai-connector")
  public ResponseEntity<AiConnectorService.Connector> selected(@PathVariable UUID id) {
    var selected = service.selected(id);
    return selected == null ? ResponseEntity.noContent().build() : ResponseEntity.ok(selected);
  }

  @GetMapping("/workspaces/{id}/ai-connector/status")
  public ProviderBindings.Status bindingStatus(@PathVariable UUID id) {
    return service.bindingStatus(id);
  }

  @PutMapping("/workspaces/{id}/ai-connector")
  public AiConnectorService.Connector select(
      @PathVariable UUID id, @Valid @RequestBody Selection request) {
    return service.select(id, request.connectorId());
  }
}
