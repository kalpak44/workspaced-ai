package io.github.kalpak44.workspacedai.agenthub.tunnel;

import io.github.kalpak44.workspacedai.agenthub.control.ConnectionStore;
import io.github.kalpak44.workspacedai.agenthub.control.ControlSocketHandler;
import io.github.kalpak44.workspacedai.agenthub.control.FeatureProperties;
import io.github.kalpak44.workspacedai.agenthub.streams.StreamConnection;
import jakarta.servlet.http.HttpServletRequest;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Component;

/** Prefer a negotiated stream; otherwise leave the legacy worker routing unchanged. */
@Component
class StreamRouter {
  record Route(StreamConnection local, URI peer) {}

  private final ConnectionStore store;
  private final ControlSocketHandler control;
  private final PeerProperties peers;
  private final boolean enabled;

  StreamRouter(
      ConnectionStore store,
      ControlSocketHandler control,
      PeerProperties peers,
      FeatureProperties features) {
    this.store = store;
    this.control = control;
    this.peers = peers;
    enabled = features.controlV1() && features.streamsV1();
  }

  Optional<Route> route(UUID vmId, HttpServletRequest request) {
    if (!enabled) return Optional.empty();
    var local = control.streams(vmId);
    if (local != null) return Optional.of(new Route(local, null));
    var owner = store.streamOwner(vmId);
    if (owner.isEmpty()) return Optional.empty();
    if (control.localPod(owner.get().pod()) || Peers.forwarded(request))
      throw TunnelException.notConnected();
    try {
      var peer = new URI("http", null, owner.get().pod(), peers.port(), null, null, null);
      if (peer.getHost() == null) throw new URISyntaxException("", "invalid pod");
      return Optional.of(new Route(null, peer));
    } catch (URISyntaxException _) {
      throw TunnelException.dropped("the instance holding the control connection is unreachable");
    }
  }
}
