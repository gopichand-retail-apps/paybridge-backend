package com.paybridge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.paybridge.persistence.WebhookOutboxRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;

/**
 * PB-03: the consumer commits its receipt, then recording the acknowledgement fails (a crash window between the two
 * commits). Redelivering must not apply the event a second time, and both attempts must be on record.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class WebhookAcknowledgementLossIntegrationTest {
  @Autowired
  private MockMvc mockMvc;

  @Autowired
  private ObjectMapper objectMapper;

  @Autowired
  private JdbcTemplate jdbc;

  @MockitoSpyBean
  private WebhookOutboxRepository outbox;

  @Test
  void aLostAcknowledgementIsRetriedAsADuplicateAndTheProjectionIsUpdatedOnce() throws Exception {
    ApiTestClient api = new ApiTestClient(mockMvc, objectMapper);
    MockHttpSession merchant = api.login("merchant-northstar");
    MockHttpSession operator = api.login("operator");
    String intentId = api.createCapturedIntent(merchant, 5_000);
    String eventId = api.firstEventId(merchant, intentId);
    doThrow(new DataAccessResourceFailureException("acknowledgement lost")).doCallRealMethod()
        .when(outbox).completeAttempt(any(), any());

    JsonNode lost = api.json(api.send(api.redeliverRequest(operator, intentId, eventId))).path("delivery");

    assertEquals("PENDING", lost.path("status").asText());
    assertEquals("ERROR", lost.path("attempts").get(0).path("outcome").asText());
    assertEquals("ACK_FAILED", lost.path("attempts").get(0).path("errorCode").asText());
    assertTrue(lost.path("nextAttemptAt").isTextual());
    assertEquals(1L, receipts(eventId), "the consumer had already committed");

    JsonNode recovered = api.json(api.send(api.redeliverRequest(operator, intentId, eventId))).path("delivery");

    assertEquals("DELIVERED", recovered.path("status").asText());
    assertEquals(2, recovered.path("attempts").size());
    assertEquals("ERROR", recovered.path("attempts").get(0).path("outcome").asText());
    assertEquals("DUPLICATE", recovered.path("attempts").get(1).path("outcome").asText());
    assertEquals(1L, receipts(eventId));
    assertEquals(5_000L, jdbc.queryForObject(
        "SELECT SUM(amount_minor) FROM webhook_events WHERE payment_intent_id = ?", Long.class, intentId));
    JsonNode reconciliation = api.json(api.send(
        api.actionRequest(operator, intentId, "reconcile", api.key("reconcile")))).path("reconciliation");
    assertEquals("MATCHED", reconciliation.path("result").asText());
  }

  private long receipts(String eventId) {
    Long count = jdbc.queryForObject("SELECT COUNT(*) FROM webhook_events WHERE event_id = ?", Long.class, eventId);
    return count == null ? 0 : count;
  }
}
