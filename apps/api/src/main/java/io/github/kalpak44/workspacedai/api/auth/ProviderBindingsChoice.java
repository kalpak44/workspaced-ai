package io.github.kalpak44.workspacedai.api.auth;

import java.util.*;

public record ProviderBindingsChoice(
    UUID id, String name, String provider, boolean trial, String authType, UUID workspaceId) {}
