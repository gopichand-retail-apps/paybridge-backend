package com.paybridge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.paybridge.api.ApiDtos.ProviderWebhookPayload;
import com.paybridge.service.WebhookSignatureService;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

/**
 * PB-03: delivery history, operator redelivery and resolution, and the receiver's replay and conflict rules,
 * through the real controllers, services and database.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class WebhookDeliveryOperationsIntegrationTest {
  @Autowired
  private MockMvc mockMvc;

  @Autowired
  private ObjectMapper objectMapper;

  @Autowired
  private JdbcTemplate jdbc;

  @Autowired
  private WebhookSignatureService signatureService;

  private ApiTestClient api;
  private MockHttpSession merchant;
  private MockHttpSession otherMerchant;
  private MockHttpSession operator;
  private MockHttpSession auditor;

  @BeforeEach
  void signIn() throws Exception {
    api = new ApiTestClient(mockMvc, objectMapper);
    merchant = api.login("merchant-northstar");
    otherMerchant = api.login("merchant-cedar");
    operator = api.login("operator");
    auditor = api.login("auditor");
  }

  @Test
  void listsEachEventsStatusAndAttemptsAndHidesThemFromOtherMerchantsAndAnonymousCallers() throws Exception {
    String intentId = api.createCapturedIntent(merchant, 5_000);

    JsonNode queued = api.json(api.send(api.deliveriesRequest(merchant, intentId))).path("webhookDeliveries");
    assertEquals(1, queued.size());
    assertEquals("PENDING", queued.get(0).path("status").asText());
    assertEquals("PAYMENT_CAPTURED", queued.get(0).path("eventType").asText());
    assertEquals(0, queued.get(0).path("attemptCount").asInt());
    assertEquals(0, queued.get(0).path("attempts").size());
    assertTrue(queued.get(0).path("payloadJson").isMissingNode(), "the signed body is never listed");

    api.send(api.actionRequest(merchant, intentId, "webhook-deliveries", api.key("deliver")));
    JsonNode delivered = api.json(api.send(api.deliveriesRequest(auditor, intentId))).path("webhookDeliveries");
    assertEquals("DELIVERED", delivered.get(0).path("status").asText());
    assertEquals(1, delivered.get(0).path("attempts").size());
    assertEquals(1, delivered.get(0).path("attempts").get(0).path("attemptNo").asInt());
    assertEquals("DELIVERED", delivered.get(0).path("attempts").get(0).path("outcome").asText());

    assertEquals(404, api.send(api.deliveriesRequest(otherMerchant, intentId)).getStatus());
    assertEquals(401, api.send(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
        .get("/api/v1/payment-intents/{id}/webhook-deliveries", intentId)).getStatus());
  }

  @Test
  void anOperatorRedeliversTheSameEventAndItIsAudited() throws Exception {
    String intentId = api.createCapturedIntent(merchant, 5_000);
    String eventId = api.firstEventId(merchant, intentId);

    MockHttpServletResponse response = api.send(api.redeliverRequest(operator, intentId, eventId));

    assertEquals(200, response.getStatus());
    JsonNode delivery = api.json(response).path("delivery");
    assertEquals(eventId, delivery.path("eventId").asText());
    assertEquals("DELIVERED", delivery.path("status").asText());
    assertEquals(1, delivery.path("attempts").size());
    assertEquals(1L, auditCount("payment.webhook.redelivered", eventId));

    MockHttpServletResponse again = api.send(api.redeliverRequest(operator, intentId, eventId));
    assertEquals(409, again.getStatus());
    assertEquals("INVALID_WEBHOOK_STATE", api.json(again).path("error").path("code").asText());
    assertEquals(1L, auditCount("payment.webhook.redelivered", eventId));
  }

  @Test
  void exhaustedAttemptsEndInFailedAndAnOperatorResolutionIsRecordedOnceWithOneAuditEvent() throws Exception {
    String intentId = api.createCapturedIntent(merchant, 5_000);
    String eventId = api.firstEventId(merchant, intentId);
    // The consumer's ledger disagrees with the event, so every attempt is rejected.
    jdbc.update("UPDATE payment_intents SET captured_amount_minor = 0 WHERE id = ?", intentId);

    for (int attempt = 1; attempt <= 8; attempt++) {
      JsonNode delivery = api.json(api.send(api.redeliverRequest(operator, intentId, eventId))).path("delivery");
      assertEquals(attempt, delivery.path("attemptCount").asInt());
      assertEquals(attempt < 8 ? "PENDING" : "FAILED", delivery.path("status").asText(), "attempt " + attempt);
      assertEquals("WEBHOOK_AMOUNT_MISMATCH", delivery.path("lastErrorCode").asText());
      assertEquals(attempt < 8, delivery.path("nextAttemptAt").isTextual(), "attempt " + attempt);
    }
    JsonNode failed = api.json(api.send(api.deliveriesRequest(operator, intentId))).path("webhookDeliveries").get(0);
    assertEquals(8, failed.path("attempts").size());
    assertEquals("REJECTED", failed.path("attempts").get(7).path("outcome").asText());

    MockHttpServletResponse resolved = api.send(api.resolveRequest(
        operator, intentId, eventId, Map.of("reason", "Settled by phone with the customer")));

    assertEquals(200, resolved.getStatus());
    JsonNode delivery = api.json(resolved).path("delivery");
    assertEquals("RESOLVED", delivery.path("status").asText());
    assertEquals("Settled by phone with the customer", delivery.path("resolutionNote").asText());
    assertTrue(delivery.path("resolvedBy").asText().length() > 0);
    assertTrue(delivery.path("resolvedAt").isTextual());
    assertEquals(1L, auditCount("payment.webhook.resolved", eventId));
    assertEquals(409, api.send(api.resolveRequest(operator, intentId, eventId, Map.of("reason", "Again please")))
        .getStatus());
    assertEquals(409, api.send(api.redeliverRequest(operator, intentId, eventId)).getStatus());
    assertEquals(1L, auditCount("payment.webhook.resolved", eventId));
  }

  @Test
  void aFailedEventCanStillBeRedeliveredOnceTheLedgerAgreesAgain() throws Exception {
    String intentId = api.createCapturedIntent(merchant, 5_000);
    String eventId = api.firstEventId(merchant, intentId);
    jdbc.update("UPDATE payment_intents SET captured_amount_minor = 0 WHERE id = ?", intentId);
    for (int attempt = 1; attempt <= 8; attempt++) {
      api.send(api.redeliverRequest(operator, intentId, eventId));
    }
    jdbc.update("UPDATE payment_intents SET captured_amount_minor = 5000 WHERE id = ?", intentId);

    JsonNode delivery = api.json(api.send(api.redeliverRequest(operator, intentId, eventId))).path("delivery");

    assertEquals("DELIVERED", delivery.path("status").asText());
    assertEquals(9, delivery.path("attempts").size());
  }

  @Test
  void onlyOperatorsMayRedeliverOrResolveAndOtherMerchantsAndAnonymousCallersAreTurnedAway() throws Exception {
    String intentId = api.createCapturedIntent(merchant, 5_000);
    String eventId = api.firstEventId(merchant, intentId);
    Map<String, String> reason = Map.of("reason", "Operator only action");

    for (MockHttpSession denied : new MockHttpSession[] { merchant, auditor }) {
      MockHttpServletResponse redeliver = api.send(api.redeliverRequest(denied, intentId, eventId));
      assertEquals(403, redeliver.getStatus());
      assertEquals("ROLE_REQUIRED", api.json(redeliver).path("error").path("code").asText());
      assertEquals(403, api.send(api.resolveRequest(denied, intentId, eventId, reason)).getStatus());
    }
    assertEquals(404, api.send(api.redeliverRequest(otherMerchant, intentId, eventId)).getStatus());
    assertEquals(404, api.send(api.resolveRequest(otherMerchant, intentId, eventId, reason)).getStatus());
    assertEquals(401, api.send(post("/api/v1/payment-intents/{id}/webhook-deliveries/{e}/redeliver",
        intentId, eventId).with(org.springframework.security.test.web.servlet.request
        .SecurityMockMvcRequestPostProcessors.csrf())).getStatus());

    assertEquals(404, api.send(api.redeliverRequest(operator, intentId, "no-such-event")).getStatus());
    String otherIntent = api.createCapturedIntent(merchant, 3_000);
    assertEquals(404, api.send(api.redeliverRequest(operator, otherIntent, eventId)).getStatus());
    assertEquals(0L, auditCount("payment.webhook.redelivered", eventId));
    assertEquals(0L, auditCount("payment.webhook.resolved", eventId));
    assertEquals("PENDING", api.json(api.send(api.deliveriesRequest(operator, intentId)))
        .path("webhookDeliveries").get(0).path("status").asText());
  }

  @Test
  void resolvingNeedsAReasonOfSensibleLength() throws Exception {
    String intentId = api.createCapturedIntent(merchant, 5_000);
    String eventId = api.firstEventId(merchant, intentId);

    for (Object body : new Object[] { Map.of(), Map.of("reason", ""), Map.of("reason", "   "),
        Map.of("reason", "abc"), Map.of("reason", "x".repeat(161)) }) {
      MockHttpServletResponse response = api.send(api.resolveRequest(operator, intentId, eventId, body));
      assertEquals(400, response.getStatus(), body.toString());
      assertEquals("INVALID_REQUEST", api.json(response).path("error").path("code").asText());
    }
    assertEquals(0L, auditCount("payment.webhook.resolved", eventId));
  }

  @Test
  void theReceiverRejectsReusedEventIdsWithDifferentBytesAndAcceptsOldEventsWithAFreshTimestamp() throws Exception {
    String intentId = api.createCapturedIntent(merchant, 5_000);
    String eventId = UUID.randomUUID().toString();
    byte[] original = body(eventId, "PAYMENT_CAPTURED", intentId, 5_000, Instant.now().minus(3, ChronoUnit.DAYS));

    MockHttpServletResponse first = receive(original, Instant.now());
    assertEquals(200, first.getStatus());
    assertEquals("DELIVERED", api.json(first).path("status").asText());
    assertEquals("DUPLICATE", api.json(receive(original, Instant.now())).path("status").asText());

    byte[] changed = body(eventId, "PAYMENT_CAPTURED", intentId, 4_000, Instant.now().minus(3, ChronoUnit.DAYS));
    MockHttpServletResponse conflict = receive(changed, Instant.now());
    assertEquals(409, conflict.getStatus());
    assertEquals("WEBHOOK_EVENT_CONFLICT", api.json(conflict).path("error").path("code").asText());
  }

  @Test
  void aSignedTimestampOlderThanFiveMinutesIsStaleEvenForAFreshEvent() throws Exception {
    String intentId = api.createCapturedIntent(merchant, 5_000);
    byte[] fresh = body(UUID.randomUUID().toString(), "PAYMENT_CAPTURED", intentId, 5_000, Instant.now());

    MockHttpServletResponse stale = receive(fresh, Instant.now().minus(6, ChronoUnit.MINUTES));

    assertEquals(401, stale.getStatus());
    assertEquals("STALE_WEBHOOK", api.json(stale).path("error").path("code").asText());
    assertEquals(200, receive(fresh, Instant.now()).getStatus());
  }

  @Test
  void anOlderEventArrivingAfterANewerOneDoesNotMoveThePaymentStatusBackwards() throws Exception {
    String intentId = api.createCapturedIntent(merchant, 5_000);
    api.send(api.refundRequest(operator, intentId, api.key("refund"), 5_000, "Full synthetic refund"));
    assertEquals("REFUNDED", status(intentId));
    Instant now = Instant.now();

    byte[] newer = body(UUID.randomUUID().toString(), "PAYMENT_REFUNDED", intentId, 5_000, now);
    byte[] older = body(UUID.randomUUID().toString(), "PAYMENT_CAPTURED", intentId, 5_000, now.minusSeconds(3_600));
    assertEquals("DELIVERED", api.json(receive(newer, now)).path("status").asText());
    assertEquals("REFUNDED", status(intentId));
    assertEquals("DELIVERED", api.json(receive(older, now)).path("status").asText());

    assertEquals("REFUNDED", status(intentId));
  }

  private String status(String intentId) throws Exception {
    return api.json(api.send(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
        .get("/api/v1/payment-intents/{id}", intentId).session(operator))).path("paymentIntent").path("status")
        .asText();
  }

  private long auditCount(String eventName, String entityId) {
    Long count = jdbc.queryForObject(
        "SELECT COUNT(*) FROM audit_events WHERE event_name = ? AND entity_id = ?", Long.class, eventName, entityId);
    return count == null ? 0 : count;
  }

  private byte[] body(String eventId, String type, String intentId, long amount, Instant occurredAt)
      throws Exception {
    return objectMapper.writeValueAsBytes(new ProviderWebhookPayload(eventId, type, intentId, amount, occurredAt));
  }

  private MockHttpServletResponse receive(byte[] body, Instant signedAt) throws Exception {
    return api.send(post("/api/v1/webhooks/receiver")
        .contentType(MediaType.APPLICATION_JSON)
        .header("PayBridge-Signature", signatureService.sign(body, signedAt.getEpochSecond()))
        .content(body));
  }
}
