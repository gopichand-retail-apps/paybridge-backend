package com.paybridge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.paybridge.api.ApiDtos.ProviderWebhookPayload;
import com.paybridge.persistence.WebhookReceiptRepository;
import com.paybridge.service.WebhookSignatureService;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;

/**
 * PB-03: two deliveries of the same event reach the receiver at once. A barrier holds both threads after the
 * "have I seen this event" read, so each one passes the duplicate check before either inserts its receipt.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class WebhookReceiverConcurrencyIntegrationTest {
  private static final int WAIT_SECONDS = 20;

  @Autowired
  private MockMvc mockMvc;

  @Autowired
  private ObjectMapper objectMapper;

  @Autowired
  private JdbcTemplate jdbc;

  @Autowired
  private WebhookSignatureService signatureService;

  @MockitoSpyBean
  private WebhookReceiptRepository repository;

  @Test
  void twoThreadsDeliveringTheSameEventGetOneDeliveredAndOneDuplicateAndNoServerError() throws Exception {
    ApiTestClient api = new ApiTestClient(mockMvc, objectMapper);
    String intentId = api.createCapturedIntent(api.login("merchant-northstar"), 5_000);
    String eventId = UUID.randomUUID().toString();
    byte[] body = objectMapper.writeValueAsBytes(
        new ProviderWebhookPayload(eventId, "PAYMENT_CAPTURED", intentId, 5_000, Instant.now()));
    String signature = signatureService.sign(body, Instant.now().getEpochSecond());

    CyclicBarrier bothHaveRead = new CyclicBarrier(2);
    AtomicInteger reads = new AtomicInteger();
    doAnswer(invocation -> {
      Object result = invocation.callRealMethod();
      if (reads.incrementAndGet() <= 2) {
        bothHaveRead.await(WAIT_SECONDS, TimeUnit.SECONDS);
      }
      return result;
    }).when(repository).findWebhookHash(anyString());

    Callable<MockHttpServletResponse> deliver = () -> api.send(post("/api/v1/webhooks/receiver")
        .contentType(MediaType.APPLICATION_JSON)
        .header("PayBridge-Signature", signature)
        .content(body));
    List<MockHttpServletResponse> responses = api.overlap(List.of(deliver, deliver));

    List<String> outcomes = new java.util.ArrayList<>();
    for (MockHttpServletResponse response : responses) {
      outcomes.add(response.getStatus() + ":" + api.json(response).path("status").asText(""));
    }
    outcomes.sort(null);
    assertEquals(List.of("200:DELIVERED", "200:DUPLICATE"), outcomes);
    assertEquals(1L, jdbc.queryForObject(
        "SELECT COUNT(*) FROM webhook_events WHERE event_id = ?", Long.class, eventId));
  }
}
