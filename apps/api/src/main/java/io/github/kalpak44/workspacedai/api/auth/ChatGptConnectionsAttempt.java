package io.github.kalpak44.workspacedai.api.auth;

import java.time.*;
import java.util.*;

public record ChatGptConnectionsAttempt(
    UUID id, String url, String instructions, Instant expiresAt, int pollSeconds) {}
