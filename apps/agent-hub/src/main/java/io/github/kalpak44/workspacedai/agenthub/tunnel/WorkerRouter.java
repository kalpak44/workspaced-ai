package io.github.kalpak44.workspacedai.agenthub.tunnel;

import jakarta.servlet.http.HttpServletRequest;
import java.net.URI;
import java.time.Duration;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

/**
 * Decides which instance carries a call to a VM's harness. A worker here is used at once; otherwise
 * the peers are asked, and the two are tried in turn until the wait runs out, so a worker that
 * connects to any instance meanwhile is found.
 */
@Component
class WorkerRouter {

  // Between rounds of asking the peers, growing so a VM that is down is not asked about too often.
  static final Duration FIRST_SLICE = Duration.ofMillis(250);
  static final Duration LAST_SLICE = Duration.ofSeconds(1);
  // A carried call was sent here for a worker that was idle a moment ago; if it has gone, the
  // sender is better off looking again than waiting here.
  static final Duration CARRIED_WAIT = Duration.ofSeconds(1);

  private final WorkerRegistry workers;
  private final Peers peers;

  WorkerRouter(WorkerRegistry workers, Peers peers) {
    this.workers = workers;
    this.peers = peers;
  }

  /**
   * Carries the call on a worker here, or through a peer that has one.
   *
   * @param local runs the call on a worker here that already carries its head
   * @param peer runs the call through that peer; empty when the peer had no worker after all and
   *     the call can still be tried elsewhere
   * @throws TunnelException 503 when no instance has a worker for the VM in time
   */
  <T> T carry(
      UUID vmId,
      WorkerListener listener,
      JsonNode head,
      HttpServletRequest request,
      Function<Worker, T> local,
      Function<URI, Optional<T>> peer) {
    // A peer only carries a call here because it saw a worker here; passing it on could loop.
    if (Peers.forwarded(request)) {
      return local.apply(
          workers
              .tryStart(vmId, listener, head, CARRIED_WAIT)
              .orElseThrow(TunnelException::notConnected));
    }
    var deadline = System.nanoTime() + workers.waitForWorker().toNanos();
    var slice = FIRST_SLICE;
    while (true) {
      var here = workers.tryStart(vmId, listener, head, Duration.ZERO);
      if (here.isPresent()) {
        return local.apply(here.get());
      }
      var holder = peers.holding(vmId, request);
      if (holder.isPresent()) {
        var carried = peer.apply(holder.get());
        if (carried.isPresent()) {
          return carried.get();
        }
      }
      var left = deadline - System.nanoTime();
      if (left <= 0) {
        throw TunnelException.notConnected();
      }
      here =
          workers.tryStart(vmId, listener, head, Duration.ofNanos(Math.min(left, slice.toNanos())));
      if (here.isPresent()) {
        return local.apply(here.get());
      }
      slice = slice.multipliedBy(2).compareTo(LAST_SLICE) > 0 ? LAST_SLICE : slice.multipliedBy(2);
    }
  }
}
