package com.paybridge.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.paybridge.api.ApiDtos.ProviderWebhookPayload;
import com.paybridge.api.ApiDtos.WebhookAck;
import com.paybridge.api.ApiException;
import com.paybridge.domain.DeliveryStatus;
import com.paybridge.persistence.WebhookOutboxRepository;
import com.paybridge.persistence.WebhookOutboxRepository.AttemptRecord;
import com.paybridge.persistence.WebhookOutboxRepository.Disposition;
import com.paybridge.persistence.WebhookOutboxRepository.OutboxEvent;
import com.paybridge.persistence.WebhookOutboxRepository.OutboxRow;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

/**
 * Sends outbox events to the in-process receiver. Each event's body is created once, when the event is queued, and
 * the same bytes are re-signed with a fresh timestamp on every attempt. Every attempt is recorded, and failures are
 * retried with bounded backoff before the event is marked FAILED for an operator.
 *
 * <p>Methods here must not run inside a caller's transaction: the receiver commits its receipt on its own, and the
 * attempt record is a separate step, so a lost acknowledgement leaves a receipt that a redelivery acknowledges as a
 * duplicate instead of applying twice.
 */
@Service
public class WebhookDeliveryService {
  public static final int SWEEP_BATCH_SIZE = 20;
  private static final Logger LOGGER = LoggerFactory.getLogger(WebhookDeliveryService.class);
  private static final String SIGNATURE_FAILURE = "INVALID_WEBHOOK_SIGNATURE";
  private static final String UNEXPECTED_ERROR = "DELIVERY_ERROR";
  private static final String ACK_FAILED = "ACK_FAILED";

  private final ObjectMapper objectMapper;
  private final WebhookSignatureService signatureService;
  private final WebhookReceiverService receiverService;
  private final WebhookOutboxRepository outbox;
  private final WebhookRetryPolicy retryPolicy;
  private final Clock clock;

  public WebhookDeliveryService(
      ObjectMapper objectMapper,
      WebhookSignatureService signatureService,
      WebhookReceiverService receiverService,
      WebhookOutboxRepository outbox,
      WebhookRetryPolicy retryPolicy,
      Clock clock) {
    this.objectMapper = objectMapper;
    this.signatureService = signatureService;
    this.receiverService = receiverService;
    this.outbox = outbox;
    this.retryPolicy = retryPolicy;
    this.clock = clock;
  }

  /** Queues an event with its body and event time frozen now; part of the caller's payment transaction. */
  public void enqueue(String intentId, String eventType, long amountMinor) {
    String eventId = UUID.randomUUID().toString();
    Instant occurredAt = clock.instant();
    String payload = serialize(new ProviderWebhookPayload(eventId, eventType, intentId, amountMinor, occurredAt));
    outbox.insert(new OutboxEvent(eventId, intentId, eventType, amountMinor, occurredAt, payload));
  }

  /** Attempts every pending event of one payment now, whether or not its retry time has come. */
  public List<WebhookAck> deliverPending(String intentId) {
    return outbox.findPendingEventIds(intentId).stream().map(this::redeliver).toList();
  }

  /** Re-sends one event's original bytes; only pending and failed events may be sent again. */
  public WebhookAck redeliver(String eventId) {
    OutboxRow row = outbox.find(eventId).orElseThrow(() -> new ApiException(
        HttpStatus.NOT_FOUND, "WEBHOOK_EVENT_NOT_FOUND", "Webhook event was not found"));
    if (!DeliveryStatus.PENDING.equals(row.status()) && !DeliveryStatus.FAILED.equals(row.status())) {
      throw new ApiException(HttpStatus.CONFLICT, "INVALID_WEBHOOK_STATE", "This webhook event cannot be redelivered");
    }
    return attempt(row);
  }

  /** Retries events whose backoff has elapsed, at most one bounded batch per call. Returns attempts made. */
  public int sweepDue() {
    int attempted = 0;
    for (String eventId : outbox.findDueEventIds(clock.instant(), SWEEP_BATCH_SIZE)) {
      try {
        redeliver(eventId);
        attempted++;
      } catch (RuntimeException exception) {
        LOGGER.warn("eventName=webhook.sweep.event outcome=failure exceptionType={}",
            exception.getClass().getSimpleName());
      }
    }
    return attempted;
  }

  private WebhookAck attempt(OutboxRow row) {
    byte[] body = bodyOf(row).getBytes(StandardCharsets.UTF_8);
    int attemptNo = outbox.claimAttempt(row.eventId());
    Instant startedAt = clock.instant();
    SendResult result = send(body, startedAt);
    AttemptRecord attempt = new AttemptRecord(
        row.eventId(), attemptNo, startedAt, clock.instant(), result.outcome(), result.errorCode());
    AttemptRecord recorded = record(attempt);
    LOGGER.info("eventName=webhook.delivery.attempted outcome={}", recorded.outcome().toLowerCase());
    return acknowledgement(recorded);
  }

  private SendResult send(byte[] body, Instant signedAt) {
    try {
      WebhookAck ack = receiverService.receive(body, signatureService.sign(body, signedAt.getEpochSecond()));
      return new SendResult(
          ack.duplicate() ? DeliveryStatus.OUTCOME_DUPLICATE : DeliveryStatus.OUTCOME_DELIVERED, null);
    } catch (ApiException exception) {
      String outcome = exception.status().is5xxServerError()
          ? DeliveryStatus.OUTCOME_ERROR : DeliveryStatus.OUTCOME_REJECTED;
      return new SendResult(outcome, exception.code());
    } catch (RuntimeException exception) {
      return new SendResult(DeliveryStatus.OUTCOME_ERROR, UNEXPECTED_ERROR);
    }
  }

  private AttemptRecord record(AttemptRecord attempt) {
    try {
      outbox.completeAttempt(attempt, dispositionFor(attempt));
      return attempt;
    } catch (DataAccessException exception) {
      LOGGER.warn("eventName=webhook.delivery.ack outcome=failure exceptionType={}",
          exception.getClass().getSimpleName());
      AttemptRecord lost = new AttemptRecord(attempt.eventId(), attempt.attemptNo(), attempt.startedAt(),
          attempt.finishedAt(), DeliveryStatus.OUTCOME_ERROR, ACK_FAILED);
      outbox.completeAttempt(lost, dispositionFor(lost));
      return lost;
    }
  }

  private Disposition dispositionFor(AttemptRecord attempt) {
    if (isSuccess(attempt.outcome())) return new Disposition(DeliveryStatus.DELIVERED, null);
    return retryPolicy.delayAfterFailure(attempt.attemptNo())
        .map(delay -> new Disposition(DeliveryStatus.PENDING, attempt.finishedAt().plus(delay)))
        .orElseGet(() -> new Disposition(DeliveryStatus.FAILED, null));
  }

  private static boolean isSuccess(String outcome) {
    return DeliveryStatus.OUTCOME_DELIVERED.equals(outcome) || DeliveryStatus.OUTCOME_DUPLICATE.equals(outcome);
  }

  private static WebhookAck acknowledgement(AttemptRecord attempt) {
    return new WebhookAck(
        attempt.eventId(),
        DeliveryStatus.OUTCOME_DUPLICATE.equals(attempt.outcome()),
        !SIGNATURE_FAILURE.equals(attempt.errorCode()),
        attempt.outcome());
  }

  /** The stored body; a legacy row without one is serialized from its fields once and then never changes. */
  private String bodyOf(OutboxRow row) {
    if (row.payloadJson() != null) return row.payloadJson();
    String built = serialize(new ProviderWebhookPayload(
        row.eventId(), row.eventType(), row.intentId(), row.amountMinor(), row.occurredAt()));
    outbox.materializePayload(row.eventId(), built);
    return outbox.find(row.eventId()).map(OutboxRow::payloadJson).orElse(built);
  }

  private String serialize(ProviderWebhookPayload payload) {
    try {
      return objectMapper.writeValueAsString(payload);
    } catch (JsonProcessingException exception) {
      throw new ApiException(HttpStatus.INTERNAL_SERVER_ERROR, "WEBHOOK_SERIALIZATION_FAILED",
          "The simulated webhook could not be created");
    }
  }

  private record SendResult(String outcome, String errorCode) {}
}
