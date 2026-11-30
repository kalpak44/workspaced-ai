package io.github.kalpak44.workspacedai.api.file;

import java.time.Instant;
import java.util.UUID;

/** What a token names; the session must still exist when it is used. */
record FileLinksGrant(UUID workspaceId, UUID sessionId, String path, Instant expiresAt) {}
