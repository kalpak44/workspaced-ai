package io.github.kalpak44.workspacedai.api;

import java.util.ArrayDeque;
import java.util.Collection;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/** Shares a concurrency budget between workspace jobs, leaving database capacity for requests. */
public final class WorkspaceJobExecutor implements AutoCloseable {

  private final ExecutorService executor;
  private final Semaphore slots;
  private final int parallelism;

  public WorkspaceJobExecutor(int parallelism, int databasePoolSize) {
    if (parallelism < 1 || parallelism >= databasePoolSize) {
      throw new IllegalArgumentException(
          "workspaced.tasks.parallelism must be positive and below the Hikari maximum pool size");
    }
    this.parallelism = parallelism;
    this.slots = new Semaphore(parallelism);
    executor =
        new ThreadPoolExecutor(
            parallelism,
            parallelism,
            0,
            TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(parallelism),
            Thread.ofVirtual().name("workspace-job-", 0).factory());
  }

  public <T> void forEach(Collection<T> items, Consumer<T> action) {
    var pending = new ArrayDeque<CompletableFuture<Void>>();
    CompletionException failure = null;
    try {
      for (var item : items) {
        if (pending.size() == parallelism) failure = drain(pending.removeFirst(), failure);
        // Backpressure keeps accepted work bounded across concurrent passes. Preserve interrupts
        // until every accepted action finishes, so a scheduler cannot release its lock early.
        slots.acquireUninterruptibly();
        try {
          pending.add(
              CompletableFuture.runAsync(
                  () -> {
                    try {
                      action.accept(item);
                    } finally {
                      slots.release();
                    }
                  },
                  executor));
        } catch (RuntimeException | Error e) {
          slots.release();
          throw e;
        }
      }
    } finally {
      while (!pending.isEmpty()) failure = drain(pending.removeFirst(), failure);
      if (failure != null) throw failure;
    }
  }

  private static CompletionException drain(
      CompletableFuture<Void> task, CompletionException failure) {
    try {
      task.join();
    } catch (CompletionException e) {
      if (failure == null) return e;
    }
    return failure;
  }

  @Override
  public void close() {
    executor.close();
  }
}
