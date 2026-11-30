package io.github.kalpak44.workspacedai.api.session;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

final class SessionStreamsHub {

  final Map<String, Set<SessionStreamsSubscriber>> sessions = new HashMap<>();

  AutoCloseable upstream;

  void add(SessionStreamsSubscriber subscriber) {
    sessions
        .computeIfAbsent(subscriber.target().harnessSessionId(), ignored -> new HashSet<>())
        .add(subscriber);
  }

  void remove(SessionStreamsSubscriber subscriber) {
    var own = sessions.get(subscriber.target().harnessSessionId());
    if (own != null) {
      own.remove(subscriber);
      if (own.isEmpty()) {
        sessions.remove(subscriber.target().harnessSessionId());
      }
    }
  }

  ArrayList<SessionStreamsSubscriber> recipients(String sessionId) {
    return sessionId == null ? all() : new ArrayList<>(sessions.getOrDefault(sessionId, Set.of()));
  }

  ArrayList<SessionStreamsSubscriber> all() {
    var all = new ArrayList<SessionStreamsSubscriber>();
    sessions.values().forEach(all::addAll);
    return all;
  }

  boolean empty() {
    return sessions.isEmpty();
  }
}
