package io.github.kalpak44.workspacedai.agenthub.tunnel;

import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.Arrays;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * The peers a headless Service resolves to, looked up on each call. The JVM keeps an answer for as
 * long as the application's main method sets, so an instance that has gone is asked only until
 * then, and a peer that cannot be reached is passed over meanwhile.
 */
@Component
class DnsPeerDirectory implements PeerDirectory {

  private static final Logger log = LoggerFactory.getLogger(DnsPeerDirectory.class);

  private final PeerProperties properties;
  private final String contextPath;

  DnsPeerDirectory(
      PeerProperties properties, @Value("${server.servlet.context-path:}") String contextPath) {
    this.properties = properties;
    this.contextPath = contextPath;
  }

  @Override
  public List<URI> others() {
    if (properties.service().isBlank()) {
      return List.of();
    }
    try {
      return Arrays.stream(InetAddress.getAllByName(properties.service()))
          .map(InetAddress::getHostAddress)
          .filter(address -> !address.equals(properties.self()))
          .map(address -> URI.create("http://" + address + ":" + properties.port() + contextPath))
          .toList();
    } catch (UnknownHostException e) {
      // No ready peer resolves to nothing at all, which is not an error.
      log.debug("no peers resolved for {}: {}", properties.service(), e.getMessage());
      return List.of();
    }
  }
}
