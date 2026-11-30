package io.github.kalpak44.workspacedai.api.auth;

import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.NotNull;

public record AiConnectorControllerAcknowledgement(@NotNull @AssertTrue Boolean accepted) {}
