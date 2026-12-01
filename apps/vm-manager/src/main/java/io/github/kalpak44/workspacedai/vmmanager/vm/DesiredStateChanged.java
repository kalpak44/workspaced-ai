package io.github.kalpak44.workspacedai.vmmanager.vm;

import java.util.UUID;

/** Published only after a nonsecret configuration change has been stored. */
public record DesiredStateChanged(UUID vmId) {}
