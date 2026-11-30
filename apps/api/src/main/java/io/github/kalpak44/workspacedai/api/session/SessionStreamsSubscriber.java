package io.github.kalpak44.workspacedai.api.session;

import io.github.kalpak44.workspacedai.api.SseOutbox;
import java.util.UUID;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

record SessionStreamsSubscriber(
    SessionServiceTarget target, UUID userId, SseEmitter emitter, SseOutbox outbox) {}
