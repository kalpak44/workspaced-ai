package io.github.kalpak44.workspacedai.api.auth;

import static io.github.kalpak44.workspacedai.api.auth.SecurityConfiguration.problem;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Set;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Refuses a change a browser sent from any other origin, a user's VM under the same site included.
 * Browsers say where a request comes from in Sec-Fetch-Site, and older ones in Origin; a request
 * with neither, or with an Authorization header, comes from no browser page.
 */
final class SecurityConfigurationSameOriginChanges extends OncePerRequestFilter {

  static final Set<String> SAFE = Set.of("GET", "HEAD", "OPTIONS");

  @Override
  protected void doFilterInternal(
      HttpServletRequest request, HttpServletResponse response, FilterChain chain)
      throws ServletException, IOException {
    if (SAFE.contains(request.getMethod())
        || request.getHeader(HttpHeaders.AUTHORIZATION) != null
        || sameOrigin(request)) {
      chain.doFilter(request, response);
      return;
    }
    problem(request, response, HttpStatus.FORBIDDEN, "changes are accepted from this site only");
  }

  static boolean sameOrigin(HttpServletRequest request) {
    var site = request.getHeader("Sec-Fetch-Site");
    if (site != null) {
      return "same-origin".equals(site) || "none".equals(site);
    }
    var origin = request.getHeader(HttpHeaders.ORIGIN);
    if (origin == null) {
      return true;
    }
    var own = request.getScheme() + "://" + request.getHeader(HttpHeaders.HOST);
    return origin.equalsIgnoreCase(own);
  }
}
