package io.github.kalpak44.workspacedai.vmmanager.vm.web.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;

@Schema(name = "StartupProgress", description = "The startup step a VM's supervisor is at")
public record StartupProgressDto(
    @Schema(
            description = "The step; one this version does not know is ignored",
            example = "HARNESS_INSTALL")
        @NotNull
        @Pattern(regexp = "[A-Z_]{1,40}")
        String step) {}
