package com.paybridge.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.paybridge.api.ApiDtos.PaymentIntentView;
import com.paybridge.api.ApiDtos.ProviderWebhookPayload;
import com.paybridge.api.ApiDtos.WebhookAck;
import com.paybridge.api.ApiException;
import com.paybridge.domain.PaymentStatus;
import com.paybridge.domain.SimulationOutcome;
import com.paybridge.persistence.PaymentRepository;
import com.paybridge.persistence.WebhookReceiptRepository;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

class WebhookServicesTest {
  private static final String SECRET = "a".repeat(32);
  private static final String INTENT_ID = "intent-webhook-test";
  private static final Instant NOW = Instant.parse("2026-12-01T10:00:00Z");
  private final ObjectMapper objectMapper = new ObjectMapper().registerModule(new JavaTimeModule());
  private PaymentRepository repository;
  private WebhookReceiptRepository webhookReceiptRepository;
  private WebhookSignatureService signatureService;
  private WebhookReceiverService receiverService;

  @BeforeEach
  void setUp() {
    repository = mock(PaymentRepository.class);
    webhookReceiptRepository = mock(WebhookReceiptRepository.class);
    signatureService = new WebhookSignatureService(SECRET, true);
    receiverService = new WebhookReceiverService(
        objectMapper, signatureService, repository, webhookReceiptRepository, Clock.fixed(NOW, ZoneOffset.UTC));
    when(webhookReceiptRepository.findWebhookHash(anyString())).thenReturn(Optional.empty());
    when(webhookReceiptRepository.insertWebhook(any(), anyString())).thenReturn(true);
    when(repository.findPayment(INTENT_ID, null)).thenReturn(Optional.of(intent(12500, 2500)));
  }

  @Test
  void enforcesConfiguredSecretRequirementsAndGeneratesADevelopmentKeyWhenAllowed() {
    assertThrows(IllegalStateException.class, () -> new WebhookSignatureService("", true));
    assertThrows(IllegalStateException.class, () -> new WebhookSignatureService("short", false));

    WebhookSignatureService local = new WebhookSignatureService("", false);
    byte[] body = { 1, 2, 3 };
    assertTrue(local.verify(body, local.sign(body, 1L)).isPresent());
  }

  @Test
  void rejectsEmptyOversizedUnsignedAndMalformedWebhookBodies() throws Exception {
    assertEquals("INVALID_WEBHOOK",
        assertThrows(ApiException.class, () -> receiverService.receive(new byte[0], null)).code());
    assertEquals("INVALID_WEBHOOK",
        assertThrows(ApiException.class, () -> receiverService.receive(new byte[16_385], "t=1,v1=00")).code());

    byte[] valid = serialize(payload("safe-event-01", "PAYMENT_CAPTURED", 12500, NOW));
    assertEquals("INVALID_WEBHOOK_SIGNATURE",
        assertThrows(ApiException.class, () -> receiverService.receive(valid, "t=1,v1=00")).code());
    assertEquals("INVALID_WEBHOOK_SIGNATURE",
        assertThrows(ApiException.class, () -> receiverService.receive(valid, null)).code());

    byte[] malformed = "{not-json}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
    assertEquals("INVALID_WEBHOOK",
        assertThrows(ApiException.class, () -> receiverService.receive(malformed, signed(malformed))).code());
  }

  @Test
  void validatesEventFields() throws Exception {
    List<ProviderWebhookPayload> invalidPayloads = List.of(
        payload("unsafe/id", "PAYMENT_CAPTURED", 12500, NOW),
        payload("safe-event-02", "PAYMENT_CAPTURED", 12500, NOW, ""),
        payload("safe-event-03", "PAYMENT_CAPTURED", 0, NOW),
        payload("safe-event-04", "PAYMENT_CAPTURED", 12500, null),
        payload("safe-event-05", "UNKNOWN_EVENT", 12500, NOW),
        new ProviderWebhookPayload("safe-event-06", null, INTENT_ID, 12500, NOW),
        new ProviderWebhookPayload(null, "PAYMENT_CAPTURED", INTENT_ID, 12500, NOW));

    for (ProviderWebhookPayload invalid : invalidPayloads) {
      byte[] raw = serialize(invalid);
      assertEquals("INVALID_WEBHOOK",
          assertThrows(ApiException.class, () -> receiverService.receive(raw, signed(raw))).code());
    }
  }

  @Test
  void appliesTheReplayWindowToTheSignedTimestampAndNotToTheEventAge() throws Exception {
    byte[] raw = serialize(payload("event-window-01", "PAYMENT_CAPTURED", 12500, NOW));

    assertEquals("STALE_WEBHOOK", assertThrows(ApiException.class, () -> receiverService.receive(
        raw, signatureService.sign(raw, NOW.minus(301, ChronoUnit.SECONDS).getEpochSecond()))).code());
    assertEquals("STALE_WEBHOOK", assertThrows(ApiException.class, () -> receiverService.receive(
        raw, signatureService.sign(raw, NOW.plus(301, ChronoUnit.SECONDS).getEpochSecond()))).code());
    assertEquals("DELIVERED", receiverService.receive(
        raw, signatureService.sign(raw, NOW.minus(300, ChronoUnit.SECONDS).getEpochSecond())).status());

    ProviderWebhookPayload oldEvent =
        payload("event-old-01", "PAYMENT_CAPTURED", 12500, NOW.minus(3, ChronoUnit.DAYS));
    byte[] oldBody = serialize(oldEvent);
    assertEquals("DELIVERED", receiverService.receive(oldBody, signed(oldBody)).status());
  }

  @Test
  void acceptsSignedEventsOnceAndRejectsReusedIdsWithDifferentPayloads() throws Exception {
    ProviderWebhookPayload payload = payload("event-captured-01", "PAYMENT_CAPTURED", 12500, NOW);
    byte[] raw = serialize(payload);
    String hash = Hashing.sha256(raw);

    when(webhookReceiptRepository.findWebhookHash(payload.eventId())).thenReturn(Optional.of(hash));
    WebhookAck duplicate = receiverService.receive(raw, signed(raw));
    assertTrue(duplicate.duplicate());
    assertEquals("DUPLICATE", duplicate.status());
    verify(webhookReceiptRepository, never()).insertWebhook(any(), anyString());

    when(webhookReceiptRepository.findWebhookHash(payload.eventId()))
        .thenReturn(Optional.of("different-payload-hash"));
    assertEquals("WEBHOOK_EVENT_CONFLICT",
        assertThrows(ApiException.class, () -> receiverService.receive(raw, signed(raw))).code());
  }

  @Test
  void aReceiptInsertedByAConcurrentDeliveryIsAnAcknowledgedDuplicateNotAnError() throws Exception {
    ProviderWebhookPayload payload = payload("event-race-01", "PAYMENT_CAPTURED", 12500, NOW);
    byte[] raw = serialize(payload);
    when(webhookReceiptRepository.insertWebhook(payload, Hashing.sha256(raw))).thenReturn(false);
    when(webhookReceiptRepository.findWebhookHash(payload.eventId()))
        .thenReturn(Optional.empty(), Optional.of(Hashing.sha256(raw)));

    WebhookAck ack = receiverService.receive(raw, signed(raw));

    assertTrue(ack.duplicate());
    assertEquals("DUPLICATE", ack.status());
  }

  @Test
  void aConcurrentDeliveryWithDifferentBytesForTheSameEventIdIsAConflict() throws Exception {
    ProviderWebhookPayload payload = payload("event-race-02", "PAYMENT_CAPTURED", 12500, NOW);
    byte[] raw = serialize(payload);
    when(webhookReceiptRepository.insertWebhook(payload, Hashing.sha256(raw))).thenReturn(false);
    when(webhookReceiptRepository.findWebhookHash(payload.eventId()))
        .thenReturn(Optional.empty(), Optional.of("hash-of-other-bytes"));

    ApiException conflict = assertThrows(ApiException.class, () -> receiverService.receive(raw, signed(raw)));

    assertEquals("WEBHOOK_EVENT_CONFLICT", conflict.code());
    assertEquals(HttpStatus.CONFLICT, conflict.status());
  }

  @Test
  void persistsCapturedAndRefundedEventsOnlyWhenTheServerLedgerAllowsTheirAmounts() throws Exception {
    ProviderWebhookPayload capture = payload("event-captured-02", "PAYMENT_CAPTURED", 12500, NOW);
    byte[] captureBody = serialize(capture);
    WebhookAck delivered = receiverService.receive(captureBody, signed(captureBody));
    assertFalse(delivered.duplicate());
    assertTrue(delivered.signatureVerified());
    assertEquals("DELIVERED", delivered.status());
    verify(webhookReceiptRepository).insertWebhook(capture, Hashing.sha256(captureBody));

    ProviderWebhookPayload refund = payload("event-refunded-01", "PAYMENT_REFUNDED", 2500, NOW);
    byte[] refundBody = serialize(refund);
    assertEquals("DELIVERED", receiverService.receive(refundBody, signed(refundBody)).status());

    assertAmountMismatch(payload("event-captured-03", "PAYMENT_CAPTURED", 12501, NOW));
    assertAmountMismatch(payload("event-refunded-02", "PAYMENT_REFUNDED", 2501, NOW));

    when(repository.findPayment("missing-intent", null)).thenReturn(Optional.empty());
    ProviderWebhookPayload missingIntent =
        payload("event-missing-01", "PAYMENT_CAPTURED", 1, NOW, "missing-intent");
    byte[] missingBody = serialize(missingIntent);
    assertEquals("PAYMENT_NOT_FOUND",
        assertThrows(ApiException.class, () -> receiverService.receive(missingBody, signed(missingBody))).code());
  }

  @Test
  void hashesTextAndRawPayloadsConsistently() {
    assertEquals(Hashing.sha256("same-content"), Hashing.sha256("same-content".getBytes(
        java.nio.charset.StandardCharsets.UTF_8)));
    assertEquals(64, Hashing.sha256("same-content").length());
  }

  private String signed(byte[] raw) {
    return signatureService.sign(raw, NOW.getEpochSecond());
  }

  private void assertAmountMismatch(ProviderWebhookPayload payload) throws Exception {
    byte[] raw = serialize(payload);
    assertEquals("WEBHOOK_AMOUNT_MISMATCH",
        assertThrows(ApiException.class, () -> receiverService.receive(raw, signed(raw))).code());
  }

  private byte[] serialize(ProviderWebhookPayload payload) throws Exception {
    return objectMapper.writeValueAsBytes(payload);
  }

  private ProviderWebhookPayload payload(String eventId, String eventType, long amount, Instant occurredAt) {
    return payload(eventId, eventType, amount, occurredAt, INTENT_ID);
  }

  private ProviderWebhookPayload payload(
      String eventId,
      String eventType,
      long amount,
      Instant occurredAt,
      String intentId) {
    return new ProviderWebhookPayload(eventId, eventType, intentId, amount, occurredAt);
  }

  private PaymentIntentView intent(long capturedAmount, long refundedAmount) {
    return new PaymentIntentView(
        INTENT_ID,
        "merchant-demo-01",
        "Northstar Goods",
        12500,
        "USD",
        "Synthetic order",
        PaymentStatus.CAPTURED,
        SimulationOutcome.APPROVE,
        capturedAmount,
        refundedAmount,
        0,
        null,
        "2026-10-30T12:00:00Z",
        "2026-10-30T12:00:00Z",
        "2026-10-30T12:01:00Z",
        "2026-10-30T12:05:00Z");
  }
}
