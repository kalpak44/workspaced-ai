package io.github.kalpak44.workspacedai.vmmanager.vm;

import java.util.Map;

public record SupervisorPropertiesRelease(
    String version, Map<String, SupervisorPropertiesArtifact> artifacts) {}
