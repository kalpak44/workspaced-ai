package io.github.kalpak44.workspacedai.api.auth;

import jakarta.validation.constraints.*;

public record ChatGptConnectionControllerStart(
    @NotBlank @Size(max = 100) String name, @NotNull @AssertTrue Boolean providerNoticeAccepted) {}
