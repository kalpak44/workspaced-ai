package io.github.kalpak44.workspacedai.api.file;

import java.time.Instant;

/** The token a link carries, and when it stops working. */
public record SessionFileServiceIssuedLink(String token, Instant expiresAt) {}
