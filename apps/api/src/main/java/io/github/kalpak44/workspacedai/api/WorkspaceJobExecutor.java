package io.github.kalpak44.workspacedai.api;

import java.util.ArrayList;
import java.util.Collection;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

/** Shares a concurrency budget between workspace jobs, leaving database capacity for requests. */
public final class WorkspaceJobExecutor implements AutoCloseable {

  private final ExecutorService executor;

  public WorkspaceJobExecutor(int parallelism, int databasePoolSize) {
    if (parallelism < 1 || parallelism >= databasePoolSize) {
      throw new IllegalArgumentException(
          "workspaced.tasks.parallelism must be positive and below the Hikari maximum pool size");
    }
    executor =
        Executors.newFixedThreadPool(
            parallelism, Thread.ofVirtual().name("workspace-job-", 0).factory());
  }

  public <T> void forEach(Collection<T> items, Consumer<T> action) {
    var pending = new ArrayList<CompletableFuture<Void>>();
    try {
      for (var item : items) {
        pending.add(CompletableFuture.runAsync(() -> action.accept(item), executor));
      }
    } finally {
      // Join also drains accepted work after submission fails, and does not release a job's
      // ShedLock early when its scheduler thread is interrupted or a worker fails.
      CompletableFuture.allOf(pending.toArray(CompletableFuture[]::new)).join();
    }
  }

  @Override
  public void close() {
    executor.close();
  }
}
