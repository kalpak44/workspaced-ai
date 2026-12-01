package io.github.kalpak44.workspacedai.agenthub.tunnel;

import io.github.kalpak44.workspacedai.agenthub.AgentHubProperties;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.IOException;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import tools.jackson.databind.JsonNode;

/**
 * The tunnel workers connected to this instance, in memory. A VM's workers are spread over every
 * instance, so a call that finds none here is carried by a peer that has one: see {@link
 * WorkerRouter}.
 */
@Component
public class WorkerRegistry {

  // One lock for every VM: a handful of VMs and a few calls a second never contend on it.
  private final ReentrantLock lock = new ReentrantLock();
  private final Condition added = lock.newCondition();
  private final Map<UUID, WorkerRegistryPool> pools = new HashMap<>();
  private final MeterRegistry meters;
  private final Duration wait;
  private final int maxWorkers;

  public WorkerRegistry(AgentHubProperties properties, MeterRegistry meters) {
    this.meters = meters;
    this.wait = properties.workerWait();
    this.maxWorkers = properties.maxWorkers();
  }

  /**
   * @return false when the VM already holds as many as it may, leaving the worker unregistered
   */
  boolean add(Worker worker) {
    lock.lock();
    try {
      var pool = pools.computeIfAbsent(worker.vmId(), _ -> new WorkerRegistryPool());
      if (pool.open >= maxWorkers) {
        return false;
      }
      pool.open++;
      pool.idle.addLast(worker);
      added.signalAll();
      return true;
    } finally {
      lock.unlock();
    }
  }

  /** Forgets a worker {@link #add} accepted, once its socket has closed, idle or busy. */
  void remove(Worker worker) {
    lock.lock();
    try {
      var pool = pools.get(worker.vmId());
      if (pool == null) {
        return;
      }
      pool.idle.remove(worker);
      if (--pool.open <= 0) {
        pools.remove(worker.vmId());
      }
    } finally {
      lock.unlock();
    }
  }

  /** How many of the VM's workers are waiting for an exchange. */
  public int idle(UUID vmId) {
    lock.lock();
    try {
      var pool = pools.get(vmId);
      return pool == null ? 0 : pool.idle.size();
    } finally {
      lock.unlock();
    }
  }

  /**
   * Takes one of the VM's idle workers and starts an exchange on it, waiting for one to come free
   * or connect. A worker whose socket died without closing fails the head, and the next is tried.
   *
   * @throws TunnelException 503 when none does in time
   */
  Worker start(UUID vmId, WorkerListener listener, JsonNode head) {
    return tryStart(vmId, listener, head, wait).orElseThrow(TunnelException::notConnected);
  }

  /** How long {@link #start} waits for a worker before it answers 503. */
  Duration waitForWorker() {
    return wait;
  }

  /**
   * Like {@link #start}, but waits only as long as given.
   *
   * @return empty when no worker came free here in time
   */
  Optional<Worker> tryStart(UUID vmId, WorkerListener listener, JsonNode head, Duration within) {
    var deadline = System.nanoTime() + within.toNanos();
    while (true) {
      var worker = take(vmId, deadline);
      if (worker == null) {
        return Optional.empty();
      }
      try {
        worker.start(listener, head);
        exchange(head, "sent");
        return Optional.of(worker);
      } catch (IOException _) {
        exchange(head, "send_failed");
        worker.close(CloseStatus.SERVER_ERROR);
      }
    }
  }

  private void exchange(JsonNode head, String outcome) {
    // Only the owning pod counts a dispatch; peer forwarding would count it twice.
    var kind = "ws".equals(head.path("type").asString()) ? "ws" : "http";
    meters.counter("agent.hub.tunnel.exchanges", "kind", kind, "outcome", outcome).increment();
  }

  // The most recent first: the longer a socket has sat idle, the likelier it is to be dead.
  private Worker take(UUID vmId, long deadline) {
    lock.lock();
    try {
      long left = deadline - System.nanoTime();
      while (true) {
        var pool = pools.get(vmId);
        var worker = pool == null ? null : pool.idle.pollLast();
        if (worker != null) {
          return worker;
        }
        left = Math.min(left, deadline - System.nanoTime());
        if (left <= 0) {
          return null;
        }
        left = added.awaitNanos(left);
      }
    } catch (InterruptedException _) {
      Thread.currentThread().interrupt();
      throw TunnelException.notConnected();
    } finally {
      lock.unlock();
    }
  }
}
