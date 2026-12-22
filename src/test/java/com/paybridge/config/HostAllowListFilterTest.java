package com.paybridge.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class HostAllowListFilterTest {
  private static final String NOT_ALLOWED_BODY = "{\"code\":\"HOST_NOT_ALLOWED\"}";

  private static MockHttpServletResponse send(HostAllowListFilter filter, String host, AtomicBoolean reached)
      throws Exception {
    MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/v1/overview");
    request.addHeader("Host", host);
    MockHttpServletResponse response = new MockHttpServletResponse();
    filter.doFilter(request, response, (incoming, outgoing) -> reached.set(true));
    return response;
  }

  @ParameterizedTest
  @ValueSource(strings = {"127.0.0.1", "127.0.0.1:5602", "localhost", "localhost:5604", "LocalHost:80",
      "[::1]", "[::1]:5602"})
  void loopbackHostsPassOnAnyPort(String host) throws Exception {
    AtomicBoolean reached = new AtomicBoolean();
    MockHttpServletResponse response = send(new HostAllowListFilter(""), host, reached);

    assertTrue(reached.get(), host);
    assertEquals(200, response.getStatus());
  }

  @ParameterizedTest
  @ValueSource(strings = {"evil.example", "evil.example:5602", "127.0.0.1.evil.example", "localhost.evil.example",
      "10.0.0.5:5602", "[::2]", "localhost:abc", "localhost:99999", "127.0.0.1:", "", " ", "[::1", "::1"})
  void everyOtherHostIsRefusedWithoutReachingTheApplication(String host) throws Exception {
    AtomicBoolean reached = new AtomicBoolean();
    MockHttpServletResponse response = send(new HostAllowListFilter(""), host, reached);

    assertFalse(reached.get(), host);
    assertEquals(421, response.getStatus(), host);
    assertEquals(NOT_ALLOWED_BODY, response.getContentAsString(), host);
    assertEquals("application/json", response.getContentType(), host);
    assertEquals("no-store", response.getHeader("Cache-Control"), host);
  }

  @Test
  void aRequestWithNoHostHeaderIsJudgedByTheServerNameTheContainerReports() throws Exception {
    MockHttpServletRequest foreign = new MockHttpServletRequest("GET", "/api/v1/overview");
    foreign.setServerName("evil.example");
    AtomicBoolean reached = new AtomicBoolean();
    MockHttpServletResponse refused = new MockHttpServletResponse();
    new HostAllowListFilter("").doFilter(foreign, refused, (in, out) -> reached.set(true));
    assertFalse(reached.get());
    assertEquals(421, refused.getStatus());

    MockHttpServletRequest local = new MockHttpServletRequest("GET", "/api/v1/overview");
    local.setServerName("127.0.0.1");
    MockHttpServletResponse allowed = new MockHttpServletResponse();
    new HostAllowListFilter("").doFilter(local, allowed, (in, out) -> reached.set(true));
    assertTrue(reached.get());
    assertEquals(200, allowed.getStatus());
  }

  @Test
  void configuredHostsPassAlongsideLoopbackWithAnyPortAndCase() throws Exception {
    HostAllowListFilter filter = new HostAllowListFilter(" Pay.Internal.Test , api.example.org ,, ");

    for (String host : new String[] {"pay.internal.test", "PAY.INTERNAL.TEST:8443", "api.example.org:5602",
        "localhost"}) {
      AtomicBoolean reached = new AtomicBoolean();
      assertEquals(200, send(filter, host, reached).getStatus(), host);
      assertTrue(reached.get(), host);
    }
    AtomicBoolean reached = new AtomicBoolean();
    assertEquals(421, send(filter, "evil.example", reached).getStatus());
    assertFalse(reached.get());
  }

  @ParameterizedTest
  @ValueSource(strings = {"*", "pay.internal.test,*", "*.example.org", "http://pay.example.org", "pay.example.org:8080",
      "pay example", "pay.example.org/path", "[::1]", "-bad.example", "bad-.example", "a..b"})
  void invalidConfigurationIsRejectedAtConstruction(String configured) {
    IllegalArgumentException failure =
        assertThrows(IllegalArgumentException.class, () -> new HostAllowListFilter(configured));

    assertTrue(failure.getMessage().contains("PAYBRIDGE_ALLOWED_HOSTS"), failure.getMessage());
  }

  @Test
  void blankOrAbsentConfigurationMeansLoopbackOnly() {
    new HostAllowListFilter(null);
    new HostAllowListFilter("");
    new HostAllowListFilter("   ");
  }

  @Test
  void aBadEnvironmentValueStopsTheApplicationContextFromStarting() {
    new ApplicationContextRunner()
        .withUserConfiguration(HostAllowListFilter.class)
        .withPropertyValues("paybridge.allowed-hosts=*")
        .run(context -> assertTrue(context.getStartupFailure() != null
            && rootMessage(context.getStartupFailure()).contains("PAYBRIDGE_ALLOWED_HOSTS")));

    new ApplicationContextRunner()
        .withUserConfiguration(HostAllowListFilter.class)
        .withPropertyValues("paybridge.allowed-hosts=pay.internal.test")
        .run(context -> assertNull(context.getStartupFailure()));
  }

  private static String rootMessage(Throwable failure) {
    Throwable cause = failure;
    while (cause.getCause() != null) {
      cause = cause.getCause();
    }
    return String.valueOf(cause.getMessage());
  }
}
