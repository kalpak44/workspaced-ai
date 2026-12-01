package io.github.kalpak44.workspacedai.agenthub.control;

import java.util.List;
import java.util.Map;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.web.socket.WebSocketExtension;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.server.support.DefaultHandshakeHandler;
import org.springframework.web.socket.server.support.WebSocketHandlerMapping;
import org.springframework.web.socket.server.support.WebSocketHttpRequestHandler;

@Configuration(proxyBeanMethods = false)
public class ControlConfiguration {
  @Bean
  WebSocketHandlerMapping controlHandlerMapping(ControlSocketHandler control) {
    var handshake =
        new DefaultHandshakeHandler() {
          @Override
          protected List<WebSocketExtension> filterRequestedExtensions(
              ServerHttpRequest request,
              List<WebSocketExtension> requested,
              List<WebSocketExtension> supported) {
            return List.of();
          }

          @Override
          protected String selectProtocol(List<String> requested, WebSocketHandler handler) {
            return null;
          }
        };
    var endpoint = new WebSocketHttpRequestHandler(control, handshake);
    endpoint.setHandshakeInterceptors(List.of(control));
    var mapping = new WebSocketHandlerMapping();
    mapping.setUrlMap(Map.of("/agent/connect", endpoint));
    mapping.setWebSocketUpgradeMatch(true);
    mapping.setOrder(Ordered.HIGHEST_PRECEDENCE);
    return mapping;
  }
}
