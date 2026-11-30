package io.github.kalpak44.workspacedai.api.session;

import io.github.kalpak44.workspacedai.api.harness.HarnessEndpoint;
import java.util.UUID;

record SessionServiceTarget(
    UUID workspaceId, UUID id, HarnessEndpoint endpoint, String path, String harnessSessionId) {}
