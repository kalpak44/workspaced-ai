package io.github.kalpak44.workspacedai.agenthub.tunnel;

import java.net.URI;
import java.util.List;

/** Where the other instances of this app are, as their base URLs, context path included. */
@FunctionalInterface
public interface PeerDirectory {

  List<URI> others();
}
