package io.github.kalpak44.workspacedai.api.auth;

import io.github.kalpak44.workspacedai.api.provider.OpenRouterKeyMetrics;
import io.swagger.v3.oas.annotations.Operation;
import jakarta.validation.Valid;
import java.util.List;
import java.util.UUID;
import org.springframework.http.CacheControl;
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
  public ResponseEntity<List<AiUsageTotal>> usage() {
    return ResponseEntity.ok()
        .cacheControl(CacheControl.noStore())
        .body(usage.totals(CurrentUser.id()));
  }

  @GetMapping("/ai-connectors")
  public List<AiConnectorServiceConnector> list() {
    return service.list();
  }

  @PostMapping("/ai-connectors")
  @ResponseStatus(HttpStatus.CREATED)
  public AiConnectorServiceConnector create(
      @Valid @RequestBody AiConnectorControllerCreate request) {
    return service.create(request.name().strip(), request.provider(), request.apiKey().strip());
  }

  @PostMapping("/ai-connectors/{id}/acknowledgement")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void acknowledge(
      @PathVariable UUID id, @Valid @RequestBody AiConnectorControllerAcknowledgement request) {
    service.acknowledge(id);
  }

  @GetMapping("/ai-connectors/{id}/metrics")
  public ResponseEntity<OpenRouterKeyMetrics> metrics(@PathVariable UUID id) {
    return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(service.metrics(id));
  }

  @DeleteMapping("/ai-connectors/{id}")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void delete(@PathVariable UUID id) {
    service.delete(id);
  }

  @Operation(
      summary = "Read workspace AI credit availability",
      description =
          "Available to all workspace members. Remaining USD is null when unavailable or unlimited. Includes percentage remaining when a positive allowance is reported. Trial connectors warn below 20% in every workspace. Other demo low warnings are hidden; exhausted credits are always reported. No connector secrets or identifiers are returned.")
  @GetMapping("/workspaces/{id}/ai-credits")
  public ResponseEntity<WorkspaceAiCredits.Status> credits(@PathVariable UUID id) {
    return ResponseEntity.ok()
        .cacheControl(CacheControl.noStore())
        .body(credits.status(id, CurrentUser.id()));
  }

  @GetMapping("/workspaces/{id}/ai-connector")
  public ResponseEntity<AiConnectorServiceConnector> selected(@PathVariable UUID id) {
    var selected = service.selected(id);
    return selected == null ? ResponseEntity.noContent().build() : ResponseEntity.ok(selected);
  }

  @GetMapping("/workspaces/{id}/ai-connector/status")
  public ProviderBindingsStatus bindingStatus(@PathVariable UUID id) {
    return service.bindingStatus(id);
  }

  @PutMapping("/workspaces/{id}/ai-connector")
  public AiConnectorServiceConnector select(
      @PathVariable UUID id, @Valid @RequestBody AiConnectorControllerSelection request) {
    return service.select(id, request.connectorId());
  }
}
