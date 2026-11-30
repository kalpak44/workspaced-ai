package io.github.kalpak44.workspacedai.api.auth;

import jakarta.validation.constraints.NotNull;
import java.util.UUID;

public record AiConnectorControllerSelection(@NotNull UUID connectorId) {}
