package io.github.kalpak44.workspacedai.api.terminal;

import java.time.Instant;
import java.util.UUID;
import org.springframework.web.socket.WebSocketSession;

// Whose connection it is, so it can be cut when that user loses the workspace.
record TerminalWebSocketHandlerOwner(
    UUID workspaceId, UUID userId, WebSocketSession session, Instant issuedAt, Instant expiresAt) {}
