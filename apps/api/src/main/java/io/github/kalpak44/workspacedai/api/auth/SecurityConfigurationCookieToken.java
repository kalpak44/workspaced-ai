package io.github.kalpak44.workspacedai.api.auth;

import static io.github.kalpak44.workspacedai.api.auth.SecurityConfiguration.COOKIE;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Arrays;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import org.springframework.http.HttpHeaders;
import org.springframework.security.web.util.matcher.RequestMatcher;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Presents the cookie's token as a bearer header. It runs after the CSRF check, so a request that
 * authenticates by cookie has had to pass it first.
 */
final class SecurityConfigurationCookieToken extends OncePerRequestFilter {

  final RequestMatcher publicPaths;

  SecurityConfigurationCookieToken(RequestMatcher publicPaths) {
    this.publicPaths = publicPaths;
  }

  @Override
  protected void doFilterInternal(
      HttpServletRequest request, HttpServletResponse response, FilterChain chain)
      throws ServletException, IOException {
    var token = cookie(request);
    if (token == null
        || request.getHeader(HttpHeaders.AUTHORIZATION) != null
        || publicPaths.matches(request)) {
      chain.doFilter(request, response);
      return;
    }
    chain.doFilter(
        new HttpServletRequestWrapper(request) {

          @Override
          public String getHeader(String name) {
            return HttpHeaders.AUTHORIZATION.equalsIgnoreCase(name)
                ? "Bearer " + token
                : super.getHeader(name);
          }

          @Override
          public Enumeration<String> getHeaders(String name) {
            return HttpHeaders.AUTHORIZATION.equalsIgnoreCase(name)
                ? Collections.enumeration(List.of("Bearer " + token))
                : super.getHeaders(name);
          }
        },
        response);
  }

  static String cookie(HttpServletRequest request) {
    if (request.getCookies() == null) {
      return null;
    }
    return Arrays.stream(request.getCookies())
        .filter(c -> COOKIE.equals(c.getName()) && !c.getValue().isBlank())
        .map(Cookie::getValue)
        .findFirst()
        .orElse(null);
  }
}
