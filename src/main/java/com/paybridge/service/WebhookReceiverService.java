package com.paybridge.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.paybridge.api.ApiDtos.PaymentIntentView;
import com.paybridge.api.ApiDtos.ProviderWebhookPayload;
import com.paybridge.api.ApiDtos.WebhookAck;
import com.paybridge.api.ApiException;
import com.paybridge.persistence.PaymentRepository;
import com.paybridge.persistence.WebhookReceiptRepository;
import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * The in-process webhook consumer. A receipt is inserted at most once per event id: a concurrent or repeated
 * delivery of the same bytes is acknowledged as a duplicate, and different bytes under one id are a conflict.
 */
@Service
public class WebhookReceiverService {
  private static final Logger LOGGER = LoggerFactory.getLogger(WebhookReceiverService.class);
  private static final Pattern SAFE_EVENT_ID = Pattern.compile("[A-Za-z0-9._:-]{1,80}");
  private static final Duration REPLAY_WINDOW = Duration.ofMinutes(5);
  private static final int MAX_BODY_BYTES = 16_384;

  private final ObjectMapper objectMapper;
  private final WebhookSignatureService signatureService;
  private final PaymentRepository paymentRepository;
  private final WebhookReceiptRepository webhookReceiptRepository;
  private final Clock clock;

  public WebhookReceiverService(
      ObjectMapper objectMapper,
      WebhookSignatureService signatureService,
      PaymentRepository paymentRepository,
      WebhookReceiptRepository webhookReceiptRepository,
      Clock clock) {
    this.objectMapper = objectMapper;
    this.signatureService = signatureService;
    this.paymentRepository = paymentRepository;
    this.webhookReceiptRepository = webhookReceiptRepository;
    this.clock = clock;
  }

  @Transactional
  public WebhookAck receive(byte[] rawPayload, String signatureHeader) {
    if (rawPayload.length == 0 || rawPayload.length > MAX_BODY_BYTES) {
      throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_WEBHOOK", "Webhook payload is invalid");
    }
    OptionalLong signedAt = signatureService.verify(rawPayload, signatureHeader);
    if (signedAt.isEmpty()) {
      throw new ApiException(HttpStatus.UNAUTHORIZED, "INVALID_WEBHOOK_SIGNATURE", "Webhook signature is invalid");
    }
    requireInsideReplayWindow(signedAt.getAsLong());

    ProviderWebhookPayload payload = parsePayload(rawPayload);
    validatePayload(payload);
    String payloadHash = Hashing.sha256(rawPayload);
    Optional<String> previousHash = webhookReceiptRepository.findWebhookHash(payload.eventId());
    if (previousHash.isPresent()) {
      return acknowledgeRepeat(payload, payloadHash, previousHash.get());
    }

    PaymentIntentView intent = paymentRepository.findPayment(payload.intentId(), null)
        .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "PAYMENT_NOT_FOUND", "Payment was not found"));
    validateAmount(payload, intent);
    if (!webhookReceiptRepository.insertWebhook(payload, payloadHash)) {
      String winnerHash = webhookReceiptRepository.findWebhookHash(payload.eventId()).orElse("");
      return acknowledgeRepeat(payload, payloadHash, winnerHash);
    }
    LOGGER.info("eventName=webhook.signature.verified outcome=success");
    return new WebhookAck(payload.eventId(), false, true, "DELIVERED");
  }

  private WebhookAck acknowledgeRepeat(ProviderWebhookPayload payload, String payloadHash, String storedHash) {
    if (!storedHash.equals(payloadHash)) {
      throw new ApiException(HttpStatus.CONFLICT, "WEBHOOK_EVENT_CONFLICT", "Event ID was reused with new content");
    }
    return new WebhookAck(payload.eventId(), true, true, "DUPLICATE");
  }

  private void requireInsideReplayWindow(long signedAtSeconds) {
    Duration skew = Duration.between(Instant.ofEpochSecond(signedAtSeconds), clock.instant()).abs();
    if (skew.compareTo(REPLAY_WINDOW) > 0) {
      throw new ApiException(
          HttpStatus.UNAUTHORIZED, "STALE_WEBHOOK", "Webhook timestamp is outside the accepted window");
    }
  }

  private ProviderWebhookPayload parsePayload(byte[] rawPayload) {
    try {
      return objectMapper.readValue(rawPayload, ProviderWebhookPayload.class);
    } catch (IOException exception) {
      throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_WEBHOOK", "Webhook payload is invalid");
    }
  }

  private void validatePayload(ProviderWebhookPayload payload) {
    if (payload.eventId() == null || !SAFE_EVENT_ID.matcher(payload.eventId()).matches()
        || payload.intentId() == null || payload.intentId().isBlank()
        || payload.amountMinor() <= 0 || payload.occurredAt() == null || payload.eventType() == null
        || !payload.eventType().equals("PAYMENT_CAPTURED") && !payload.eventType().equals("PAYMENT_REFUNDED")) {
      throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_WEBHOOK", "Webhook payload is invalid");
    }
  }

  private void validateAmount(ProviderWebhookPayload payload, PaymentIntentView intent) {
    long maximumAmount = payload.eventType().equals("PAYMENT_CAPTURED")
        ? intent.capturedAmountMinor()
        : intent.refundedAmountMinor();
    if (payload.amountMinor() > maximumAmount) {
      throw new ApiException(
          HttpStatus.CONFLICT, "WEBHOOK_AMOUNT_MISMATCH", "Webhook amount does not match the payment");
    }
  }
}
