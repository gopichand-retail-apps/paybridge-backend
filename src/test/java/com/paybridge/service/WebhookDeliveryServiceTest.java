package com.paybridge.service;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.paybridge.api.ApiDtos.ProviderWebhookPayload;
import com.paybridge.api.ApiDtos.WebhookAck;
import com.paybridge.api.ApiException;
import com.paybridge.persistence.WebhookOutboxRepository;
import com.paybridge.persistence.WebhookOutboxRepository.AttemptRecord;
import com.paybridge.persistence.WebhookOutboxRepository.Disposition;
import com.paybridge.persistence.WebhookOutboxRepository.OutboxEvent;
import com.paybridge.persistence.WebhookOutboxRepository.OutboxRow;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.HttpStatus;

class WebhookDeliveryServiceTest {
  private static final String INTENT_ID = "intent-delivery-test";
  private static final String EVENT_ID = "event-delivery-01";
  private static final Instant START = Instant.parse("2026-12-01T10:00:00Z");
  private static final String BODY = "{\"eventId\":\"event-delivery-01\",\"eventType\":\"PAYMENT_CAPTURED\","
      + "\"intentId\":\"intent-delivery-test\",\"amountMinor\":4820,\"occurredAt\":\"2026-12-01T09:00:00Z\"}";

  private final ObjectMapper objectMapper = new ObjectMapper().registerModule(new JavaTimeModule())
      .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
  private final WebhookSignatureService signatureService = new WebhookSignatureService("a".repeat(32), true);
  private WebhookOutboxRepository outbox;
  private WebhookReceiverService receiver;
  private MutableClock clock;
  private WebhookDeliveryService service;

  @BeforeEach
  void setUp() {
    outbox = mock(WebhookOutboxRepository.class);
    receiver = mock(WebhookReceiverService.class);
    clock = new MutableClock(START);
    service = new WebhookDeliveryService(
        objectMapper, signatureService, receiver, outbox, new WebhookRetryPolicy(() -> 1.0), clock);
    when(outbox.find(EVENT_ID)).thenReturn(Optional.of(row("PENDING", 0, BODY)));
    when(outbox.claimAttempt(EVENT_ID)).thenReturn(1);
  }

  @Test
  void enqueueFreezesTheBodyAndTheEventTimeOnceAtCreation() throws Exception {
    service.enqueue(INTENT_ID, "PAYMENT_REFUNDED", 700);

    ArgumentCaptor<OutboxEvent> captor = ArgumentCaptor.forClass(OutboxEvent.class);
    verify(outbox).insert(captor.capture());
    OutboxEvent stored = captor.getValue();
    ProviderWebhookPayload parsed = objectMapper.readValue(stored.payloadJson(), ProviderWebhookPayload.class);
    assertEquals(new ProviderWebhookPayload(stored.eventId(), "PAYMENT_REFUNDED", INTENT_ID, 700, START), parsed);
    assertEquals(START, stored.occurredAt());
    assertEquals(36, stored.eventId().length());
  }

  @Test
  void enqueueFailsCleanlyWhenTheBodyCannotBeSerialized() throws Exception {
    ObjectMapper failing = mock(ObjectMapper.class);
    when(failing.writeValueAsString(any())).thenThrow(new JsonProcessingException("boom") {});
    WebhookDeliveryService broken = new WebhookDeliveryService(
        failing, signatureService, receiver, outbox, new WebhookRetryPolicy(), clock);

    ApiException failure = assertThrows(ApiException.class, () -> broken.enqueue(INTENT_ID, "PAYMENT_CAPTURED", 1));

    assertEquals("WEBHOOK_SERIALIZATION_FAILED", failure.code());
    assertEquals(HttpStatus.INTERNAL_SERVER_ERROR, failure.status());
    verify(outbox, never()).insert(any());
  }

  @Test
  void deliversTheStoredBytesSignedWithTheDeliveryTimeAndRecordsTheAttempt() {
    clock.set(START.plusSeconds(90));
    when(receiver.receive(any(byte[].class), anyString()))
        .thenReturn(new WebhookAck(EVENT_ID, false, true, "DELIVERED"));

    WebhookAck ack = service.redeliver(EVENT_ID);

    ArgumentCaptor<byte[]> body = ArgumentCaptor.forClass(byte[].class);
    ArgumentCaptor<String> header = ArgumentCaptor.forClass(String.class);
    verify(receiver).receive(body.capture(), header.capture());
    assertArrayEquals(BODY.getBytes(StandardCharsets.UTF_8), body.getValue());
    assertEquals(OptionalLong.of(START.plusSeconds(90).getEpochSecond()),
        signatureService.verify(body.getValue(), header.getValue()));
    assertEquals("DELIVERED", ack.status());
    verify(outbox).completeAttempt(
        new AttemptRecord(EVENT_ID, 1, clock.instant(), clock.instant(), "DELIVERED", null),
        new Disposition("DELIVERED", null));
  }

  @Test
  void aRetryOfAnOldEventSendsTheSameBytesWithAFreshTimestamp() {
    when(receiver.receive(any(byte[].class), anyString()))
        .thenThrow(new ApiException(HttpStatus.BAD_GATEWAY, "TEMPORARY", "down"))
        .thenReturn(new WebhookAck(EVENT_ID, false, true, "DELIVERED"));
    service.redeliver(EVENT_ID);
    clock.set(START.plus(Duration.ofHours(2)));
    when(outbox.claimAttempt(EVENT_ID)).thenReturn(2);

    service.redeliver(EVENT_ID);

    ArgumentCaptor<byte[]> body = ArgumentCaptor.forClass(byte[].class);
    ArgumentCaptor<String> header = ArgumentCaptor.forClass(String.class);
    verify(receiver, times(2)).receive(body.capture(), header.capture());
    assertArrayEquals(body.getAllValues().get(0), body.getAllValues().get(1));
    assertEquals(START.getEpochSecond(),
        signatureService.verify(body.getAllValues().get(0), header.getAllValues().get(0)).orElseThrow());
    assertEquals(START.plus(Duration.ofHours(2)).getEpochSecond(),
        signatureService.verify(body.getAllValues().get(1), header.getAllValues().get(1)).orElseThrow());
  }

  @Test
  void aDuplicateAckCountsAsDeliveredAndIsRecordedAsADuplicateAttempt() {
    when(receiver.receive(any(byte[].class), anyString()))
        .thenReturn(new WebhookAck(EVENT_ID, true, true, "DUPLICATE"));

    WebhookAck ack = service.redeliver(EVENT_ID);

    assertTrue(ack.duplicate());
    verify(outbox).completeAttempt(
        new AttemptRecord(EVENT_ID, 1, START, START, "DUPLICATE", null), new Disposition("DELIVERED", null));
  }

  @Test
  void aRejectedAttemptSchedulesABackedOffRetryAndKeepsTheEventPending() {
    when(receiver.receive(any(byte[].class), anyString()))
        .thenThrow(new ApiException(HttpStatus.CONFLICT, "WEBHOOK_AMOUNT_MISMATCH", "no"));

    WebhookAck ack = service.redeliver(EVENT_ID);

    assertEquals("REJECTED", ack.status());
    assertTrue(ack.signatureVerified());
    verify(outbox).completeAttempt(
        new AttemptRecord(EVENT_ID, 1, START, START, "REJECTED", "WEBHOOK_AMOUNT_MISMATCH"),
        new Disposition("PENDING", START.plusSeconds(30)));
  }

  @Test
  void aSignatureFailureIsReportedAsUnverified() {
    when(receiver.receive(any(byte[].class), anyString()))
        .thenThrow(new ApiException(HttpStatus.UNAUTHORIZED, "INVALID_WEBHOOK_SIGNATURE", "no"));

    assertFalse(service.redeliver(EVENT_ID).signatureVerified());
  }

  @Test
  void aServerSideOrUnexpectedFailureIsRecordedAsAnErrorAttempt() {
    when(receiver.receive(any(byte[].class), anyString()))
        .thenThrow(new ApiException(HttpStatus.INTERNAL_SERVER_ERROR, "INTERNAL_ERROR", "boom"))
        .thenThrow(new IllegalStateException("boom"));

    service.redeliver(EVENT_ID);
    when(outbox.claimAttempt(EVENT_ID)).thenReturn(2);
    service.redeliver(EVENT_ID);

    verify(outbox).completeAttempt(
        new AttemptRecord(EVENT_ID, 1, START, START, "ERROR", "INTERNAL_ERROR"),
        new Disposition("PENDING", START.plusSeconds(30)));
    verify(outbox).completeAttempt(
        new AttemptRecord(EVENT_ID, 2, START, START, "ERROR", "DELIVERY_ERROR"),
        new Disposition("PENDING", START.plusSeconds(60)));
  }

  @Test
  void theEighthFailedAttemptMarksTheEventFailedWithNoFurtherRetry() {
    when(outbox.find(EVENT_ID)).thenReturn(Optional.of(row("PENDING", 7, BODY)));
    when(outbox.claimAttempt(EVENT_ID)).thenReturn(8);
    when(receiver.receive(any(byte[].class), anyString()))
        .thenThrow(new ApiException(HttpStatus.CONFLICT, "WEBHOOK_AMOUNT_MISMATCH", "no"));

    service.redeliver(EVENT_ID);

    verify(outbox).completeAttempt(
        new AttemptRecord(EVENT_ID, 8, START, START, "REJECTED", "WEBHOOK_AMOUNT_MISMATCH"),
        new Disposition("FAILED", null));
  }

  @Test
  void aFailedEventCanBeRedeliveredAndStaysFailedWhileItKeepsFailing() {
    when(outbox.find(EVENT_ID)).thenReturn(Optional.of(row("FAILED", 8, BODY)));
    when(outbox.claimAttempt(EVENT_ID)).thenReturn(9);
    when(receiver.receive(any(byte[].class), anyString()))
        .thenThrow(new ApiException(HttpStatus.CONFLICT, "WEBHOOK_AMOUNT_MISMATCH", "no"));

    service.redeliver(EVENT_ID);

    verify(outbox).completeAttempt(
        new AttemptRecord(EVENT_ID, 9, START, START, "REJECTED", "WEBHOOK_AMOUNT_MISMATCH"),
        new Disposition("FAILED", null));
  }

  @Test
  void whenTheAcknowledgementCannotBeSavedTheAttemptIsStillRecordedAsAnErrorAndRetried() {
    when(receiver.receive(any(byte[].class), anyString()))
        .thenReturn(new WebhookAck(EVENT_ID, false, true, "DELIVERED"));
    doThrow(new DataAccessResourceFailureException("connection lost")).doNothing()
        .when(outbox).completeAttempt(
            new AttemptRecord(EVENT_ID, 1, START, START, "DELIVERED", null), new Disposition("DELIVERED", null));

    WebhookAck ack = service.redeliver(EVENT_ID);

    assertEquals("ERROR", ack.status());
    verify(outbox).completeAttempt(
        new AttemptRecord(EVENT_ID, 1, START, START, "ERROR", "ACK_FAILED"),
        new Disposition("PENDING", START.plusSeconds(30)));
  }

  @Test
  void aLegacyRowWithoutABodyGetsOneSerializedFromItsFieldsAndThenKeepsIt() throws Exception {
    OutboxRow legacy = row("PENDING", 0, null);
    String serialized = objectMapper.writeValueAsString(new ProviderWebhookPayload(
        EVENT_ID, "PAYMENT_CAPTURED", INTENT_ID, 4820, Instant.parse("2026-12-01T09:00:00Z")));
    when(outbox.find(EVENT_ID))
        .thenReturn(Optional.of(legacy), Optional.of(row("PENDING", 0, serialized)));
    when(receiver.receive(any(byte[].class), anyString()))
        .thenReturn(new WebhookAck(EVENT_ID, false, true, "DELIVERED"));

    service.redeliver(EVENT_ID);

    verify(outbox).materializePayload(EVENT_ID, serialized);
    ArgumentCaptor<byte[]> body = ArgumentCaptor.forClass(byte[].class);
    verify(receiver).receive(body.capture(), anyString());
    assertEquals(serialized, new String(body.getValue(), StandardCharsets.UTF_8));
  }

  @Test
  void onlyPendingAndFailedEventsCanBeRedelivered() {
    when(outbox.find(EVENT_ID)).thenReturn(Optional.of(row("DELIVERED", 1, BODY)));
    assertEquals("INVALID_WEBHOOK_STATE", codeOf(() -> service.redeliver(EVENT_ID)));
    when(outbox.find(EVENT_ID)).thenReturn(Optional.of(row("RESOLVED", 1, BODY)));
    assertEquals("INVALID_WEBHOOK_STATE", codeOf(() -> service.redeliver(EVENT_ID)));
    when(outbox.find("missing")).thenReturn(Optional.empty());
    assertEquals("WEBHOOK_EVENT_NOT_FOUND", codeOf(() -> service.redeliver("missing")));
    verify(receiver, never()).receive(any(byte[].class), anyString());
    verify(outbox, never()).claimAttempt(anyString());
  }

  @Test
  void deliverPendingAttemptsEveryPendingEventForTheIntent() {
    when(outbox.findPendingEventIds(INTENT_ID)).thenReturn(List.of(EVENT_ID));
    when(receiver.receive(any(byte[].class), anyString()))
        .thenReturn(new WebhookAck(EVENT_ID, false, true, "DELIVERED"));

    List<WebhookAck> acks = service.deliverPending(INTENT_ID);

    assertEquals(List.of("DELIVERED"), acks.stream().map(WebhookAck::status).toList());
    when(outbox.findPendingEventIds(INTENT_ID)).thenReturn(List.of());
    assertTrue(service.deliverPending(INTENT_ID).isEmpty());
  }

  @Test
  void theSweepRetriesOnlyDueEventsInABoundedBatchAndSurvivesOneBrokenEvent() {
    when(outbox.findDueEventIds(START, WebhookDeliveryService.SWEEP_BATCH_SIZE))
        .thenReturn(List.of("broken-event", EVENT_ID));
    when(outbox.find("broken-event")).thenThrow(new DataAccessResourceFailureException("down"));
    when(receiver.receive(any(byte[].class), anyString()))
        .thenReturn(new WebhookAck(EVENT_ID, false, true, "DELIVERED"));

    int attempted = service.sweepDue();

    assertEquals(1, attempted);
    assertEquals(20, WebhookDeliveryService.SWEEP_BATCH_SIZE);
    verify(outbox, times(1)).completeAttempt(any(), any());
    verify(outbox, never()).findPendingEventIds(anyString());
    verify(outbox).findDueEventIds(eq(START), eq(20));
  }

  private static String codeOf(org.junit.jupiter.api.function.Executable call) {
    return assertThrows(ApiException.class, call).code();
  }

  private OutboxRow row(String status, int attempts, String payload) {
    return new OutboxRow(EVENT_ID, INTENT_ID, "PAYMENT_CAPTURED", 4820, status, payload,
        Instant.parse("2026-12-01T09:00:00Z"), Instant.parse("2026-12-01T09:00:00Z"), null, attempts, null, null,
        null, null, null);
  }

  private static final class MutableClock extends Clock {
    private Instant current;

    private MutableClock(Instant current) {
      this.current = current;
    }

    void set(Instant instant) {
      current = instant;
    }

    @Override
    public ZoneId getZone() {
      return ZoneId.of("UTC");
    }

    @Override
    public Clock withZone(ZoneId zone) {
      return this;
    }

    @Override
    public Instant instant() {
      return current;
    }
  }
}
