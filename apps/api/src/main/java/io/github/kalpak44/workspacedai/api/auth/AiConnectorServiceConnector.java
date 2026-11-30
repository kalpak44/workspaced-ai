package io.github.kalpak44.workspacedai.api.auth;

import java.util.UUID;

public record AiConnectorServiceConnector(
    UUID id, String name, String provider, boolean trial, String authType, UUID workspaceId) {}
