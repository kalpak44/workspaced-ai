package io.github.kalpak44.workspacedai.api.auth;

import static io.github.kalpak44.workspacedai.api.auth.SecurityConfiguration.problem;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.http.HttpStatus;
import org.springframework.security.web.util.matcher.RequestMatcher;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * The public ingress overwrites X-Forwarded-Host, so only the private scrape host or a direct
 * in-cluster request may reach Prometheus. Reject before authentication to keep the endpoint
 * hidden.
 */
final class SecurityConfigurationMetricsScrape extends OncePerRequestFilter {

  private final RequestMatcher endpoint = SecurityConfiguration.matcher("/actuator/prometheus");
  private final String scrapeHost;

  SecurityConfigurationMetricsScrape(String scrapeHost) {
    this.scrapeHost = hostname(scrapeHost);
  }

  @Override
  protected boolean shouldNotFilter(HttpServletRequest request) {
    return !endpoint.matches(request);
  }

  @Override
  protected void doFilterInternal(
      HttpServletRequest request, HttpServletResponse response, FilterChain chain)
      throws ServletException, IOException {
    var hosts = request.getHeaders("X-Forwarded-Host");
    if (!hosts.hasMoreElements()) {
      chain.doFilter(request, response);
      return;
    }
    var host = hosts.nextElement();
    if (!scrapeHost.isEmpty()
        && !hosts.hasMoreElements()
        && scrapeHost.equalsIgnoreCase(hostname(host))) {
      chain.doFilter(request, response);
      return;
    }
    problem(request, response, HttpStatus.NOT_FOUND, "not found");
  }

  private static String hostname(String host) {
    return host.replaceFirst(":\\d+$", "");
  }
}
