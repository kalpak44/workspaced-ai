package io.github.kalpak44.workspacedai.api.file;

import io.github.kalpak44.workspacedai.api.harness.Harness;
import java.time.Instant;

/** A file being sent to whoever holds its link. */
public record SessionFileServiceDownload(
    String name, Harness.HarnessFile file, Instant expiresAt) {}
