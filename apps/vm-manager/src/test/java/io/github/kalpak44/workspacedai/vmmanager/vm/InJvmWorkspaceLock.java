package io.github.kalpak44.workspacedai.vmmanager.vm;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/** Serializes per workspace within this JVM, for tests of the services above the database. */
public class InJvmWorkspaceLock implements WorkspaceLock {

  private final Map<UUID, Object> locks = new ConcurrentHashMap<>();

  @Override
  public <T> T call(UUID workspaceId, Supplier<T> action) {
    synchronized (locks.computeIfAbsent(workspaceId, _ -> new Object())) {
      return action.get();
    }
  }
}
