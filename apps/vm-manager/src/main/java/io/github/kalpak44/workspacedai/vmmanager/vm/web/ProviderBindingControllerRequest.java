package io.github.kalpak44.workspacedai.vmmanager.vm.web;

import jakarta.validation.constraints.*;

public record ProviderBindingControllerRequest(
    @Min(1) long revision, @NotBlank String provider, @NotBlank @Size(max = 1000) String key) {

  @Override
  public String toString() {
    return "ProviderBinding[revision=" + revision + ", provider=" + provider + "]";
  }
}
