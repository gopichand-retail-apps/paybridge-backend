package com.paybridge;

import static org.hamcrest.Matchers.equalTo;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

/** PB-R2: a request whose Host header is not an allowed name never reaches the application. */
@SpringBootTest(properties = "paybridge.allowed-hosts=pay.internal.test")
@AutoConfigureMockMvc
@ActiveProfiles("test")
class HostHeaderIntegrationTest {
  @Autowired
  private MockMvc mockMvc;

  @Test
  void aForeignHostIsRefusedOnTheHealthEndpoint() throws Exception {
    mockMvc.perform(get("/actuator/health").header("Host", "evil.example"))
        .andExpect(status().is(421))
        .andExpect(jsonPath("$.code", equalTo("HOST_NOT_ALLOWED")))
        .andExpect(header().string("Cache-Control", "no-store"));
  }

  @Test
  void aForeignHostIsRefusedOnAnApiRouteBeforeAuthenticationIsConsulted() throws Exception {
    mockMvc.perform(get("/api/v1/overview").header("Host", "evil.example:5602"))
        .andExpect(status().is(421))
        .andExpect(jsonPath("$.code", equalTo("HOST_NOT_ALLOWED")))
        .andExpect(header().string("Cache-Control", "no-store"))
        .andExpect(header().doesNotExist("X-Request-ID"));
  }

  @Test
  void aForeignHostIsRefusedOnTheWebhookReceiver() throws Exception {
    mockMvc.perform(post("/api/v1/webhooks/receiver")
            .with(csrf())
            .header("Host", "evil.example")
            .contentType(MediaType.APPLICATION_JSON)
            .content("{}"))
        .andExpect(status().is(421))
        .andExpect(content().json("{\"code\":\"HOST_NOT_ALLOWED\"}"))
        .andExpect(header().string("Cache-Control", "no-store"));
  }

  @Test
  void loopbackHostsReachTheApplicationOnAnyPort() throws Exception {
    for (String host : new String[] {"127.0.0.1:5602", "localhost:5604", "[::1]:5602", "localhost"}) {
      mockMvc.perform(get("/actuator/health").header("Host", host))
          .andExpect(status().isOk())
          .andExpect(header().exists("X-Request-ID"));
    }
  }

  @Test
  void aHostNamedInTheEnvironmentSettingReachesTheApplication() throws Exception {
    mockMvc.perform(get("/actuator/health").header("Host", "pay.internal.test:8443"))
        .andExpect(status().isOk());
  }
}
