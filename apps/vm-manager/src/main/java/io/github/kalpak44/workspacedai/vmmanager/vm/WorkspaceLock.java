package io.github.kalpak44.workspacedai.vmmanager.vm;

import java.util.UUID;
import java.util.function.Supplier;

/**
 * Runs one action at a time per workspace across every instance, so two first requests for one
 * workspace cannot both create a server.
 *
 * @see PostgresWorkspaceLock
 */
@FunctionalInterface
public interface WorkspaceLock {

  <T> T call(UUID workspaceId, Supplier<T> action);
}
