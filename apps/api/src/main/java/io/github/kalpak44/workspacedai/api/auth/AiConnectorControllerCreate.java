package io.github.kalpak44.workspacedai.api.auth;

import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

public record AiConnectorControllerCreate(
    @NotBlank @Size(max = 100) String name,
    @NotBlank String provider,
    @NotBlank @Size(max = 1000) String apiKey,
    @NotNull @AssertTrue(message = "Acknowledge the third-party AI notice")
        Boolean providerNoticeAccepted) {}
