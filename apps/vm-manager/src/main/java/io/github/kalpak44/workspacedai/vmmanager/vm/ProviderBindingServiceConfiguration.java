package io.github.kalpak44.workspacedai.vmmanager.vm;

import java.util.Map;
import java.util.TreeSet;

public record ProviderBindingServiceConfiguration(Map<String, String> environment, Long revision) {

  @Override
  public String toString() {
    return "ProviderConfiguration[revision="
        + revision
        + ", variables="
        + new TreeSet<>(environment.keySet())
        + "]";
  }
}
