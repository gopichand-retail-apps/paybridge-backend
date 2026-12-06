package com.paybridge.config;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Refuses any request whose Host header is not a name this API is meant to answer to (PB-R2).
 *
 * <p>The API listens on loopback only, so a browser reaching it under another name is a DNS-rebinding attempt: the
 * attacker's page resolves its own name to 127.0.0.1 and the browser then treats the API as same-origin. Checking
 * the Host header closes that. Loopback names pass on any port; extra names come from
 * {@code PAYBRIDGE_ALLOWED_HOSTS}. This filter runs before the request id filter and Spring Security, so a refused
 * request is not authenticated, logged with a correlation id or counted as a session request.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class HostAllowListFilter extends OncePerRequestFilter {
  static final String SETTING = "PAYBRIDGE_ALLOWED_HOSTS";
  private static final Set<String> LOOPBACK_HOSTS = Set.of("127.0.0.1", "localhost", "[::1]");
  private static final Pattern HOST_NAME = Pattern.compile(
      "(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?)(?:\\.[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?)*");
  private static final byte[] REFUSAL = "{\"code\":\"HOST_NOT_ALLOWED\"}".getBytes(StandardCharsets.UTF_8);

  private final Set<String> allowedHosts;

  public HostAllowListFilter(@Value("${paybridge.allowed-hosts:}") String configuredHosts) {
    Set<String> hosts = new java.util.HashSet<>(LOOPBACK_HOSTS);
    if (configuredHosts != null) {
      for (String entry : configuredHosts.split(",")) {
        String host = entry.trim().toLowerCase(Locale.ROOT);
        if (host.isEmpty()) {
          continue;
        }
        if (!HOST_NAME.matcher(host).matches()) {
          throw new IllegalArgumentException(SETTING + " must be a comma-separated list of host names without "
              + "scheme, port, path or wildcard; rejected entry: '" + entry.trim() + "'");
        }
        hosts.add(host);
      }
    }
    this.allowedHosts = Set.copyOf(hosts);
  }

  @Override
  protected boolean shouldNotFilterAsyncDispatch() {
    return false;
  }

  @Override
  protected boolean shouldNotFilterErrorDispatch() {
    return false;
  }

  @Override
  protected void doFilterInternal(
      HttpServletRequest request,
      HttpServletResponse response,
      FilterChain filterChain) throws ServletException, IOException {
    // HTTP/1.1 requires Host; for an HTTP/1.0 request without one the container reports its own server name.
    String header = request.getHeader("Host");
    String host = hostName(header != null ? header : request.getServerName());
    if (host != null && allowedHosts.contains(host)) {
      filterChain.doFilter(request, response);
      return;
    }
    response.setStatus(421);
    response.setHeader("Cache-Control", "no-store");
    response.setContentType("application/json");
    response.getOutputStream().write(REFUSAL);
  }

  /** The lower-cased host without its port, or null when the header is absent or malformed. */
  private static String hostName(String header) {
    if (header == null || header.isBlank()) {
      return null;
    }
    String value = header.trim().toLowerCase(Locale.ROOT);
    String host;
    String port = null;
    if (value.startsWith("[")) {
      int close = value.indexOf(']');
      if (close < 0) {
        return null;
      }
      host = value.substring(0, close + 1);
      String rest = value.substring(close + 1);
      if (!rest.isEmpty()) {
        if (rest.charAt(0) != ':') {
          return null;
        }
        port = rest.substring(1);
      }
    } else {
      int colon = value.indexOf(':');
      if (colon >= 0) {
        host = value.substring(0, colon);
        port = value.substring(colon + 1);
      } else {
        host = value;
      }
      if (host.contains(":")) {
        return null;
      }
    }
    if (port != null && !validPort(port)) {
      return null;
    }
    return host;
  }

  private static boolean validPort(String port) {
    if (port.isEmpty() || port.length() > 5) {
      return false;
    }
    for (int i = 0; i < port.length(); i++) {
      if (!Character.isDigit(port.charAt(i))) {
        return false;
      }
    }
    return Integer.parseInt(port) <= 65535;
  }
}
