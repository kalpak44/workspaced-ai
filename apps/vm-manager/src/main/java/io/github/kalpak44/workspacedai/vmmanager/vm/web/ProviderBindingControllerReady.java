package io.github.kalpak44.workspacedai.vmmanager.vm.web;

import jakarta.validation.constraints.*;

public record ProviderBindingControllerReady(@NotNull @Min(1) Long revision) {}
