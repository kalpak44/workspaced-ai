package io.github.kalpak44.workspacedai.api.auth;

import java.util.*;

public record ProviderBindingsStatus(
    ProviderBindingsChoice active,
    ProviderBindingsChoice pending,
    List<ProviderBindingsChoice> choices,
    String phase,
    String error,
    boolean restartRequired,
    boolean chatGptSetup) {}
