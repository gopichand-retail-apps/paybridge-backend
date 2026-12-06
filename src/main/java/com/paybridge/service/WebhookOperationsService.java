package com.paybridge.service;

import com.paybridge.api.ApiDtos.PaymentIntentView;
import com.paybridge.api.ApiDtos.WebhookAttemptView;
import com.paybridge.api.ApiDtos.WebhookDeliveryView;
import com.paybridge.api.ApiException;
import com.paybridge.domain.AppRole;
import com.paybridge.domain.DemoPrincipal;
import com.paybridge.persistence.AuditRepository;
import com.paybridge.persistence.PaymentRepository;
import com.paybridge.persistence.WebhookOutboxRepository;
import com.paybridge.persistence.WebhookOutboxRepository.DeliveryRecord;
import com.paybridge.persistence.WebhookOutboxRepository.OutboxRow;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Delivery history for a payment, and the two operator actions on a delivery: redeliver the original bytes, or
 * resolve it with a reason. Scoped like the payment itself: another merchant's payment is simply not found.
 */
@Service
public class WebhookOperationsService {
  private static final String ENTITY_TYPE = "webhook_delivery";

  private final PaymentRepository paymentRepository;
  private final AuditRepository auditRepository;
  private final WebhookOutboxRepository outbox;
  private final WebhookDeliveryService deliveryService;
  private final Clock clock;

  public WebhookOperationsService(
      PaymentRepository paymentRepository,
      AuditRepository auditRepository,
      WebhookOutboxRepository outbox,
      WebhookDeliveryService deliveryService,
      Clock clock) {
    this.paymentRepository = paymentRepository;
    this.auditRepository = auditRepository;
    this.outbox = outbox;
    this.deliveryService = deliveryService;
    this.clock = clock;
  }

  @Transactional(readOnly = true)
  public List<WebhookDeliveryView> deliveries(DemoPrincipal principal, String intentId) {
    requireAccessible(intentId, principal);
    return outbox.listForIntent(intentId).stream().map(WebhookOperationsService::view).toList();
  }

  /** Not transactional: the receiver commits its receipt before the attempt is recorded. */
  public WebhookDeliveryView redeliver(DemoPrincipal principal, String intentId, String eventId) {
    PaymentIntentView intent = requireOperatorOwning(principal, intentId, eventId);
    deliveryService.redeliver(eventId);
    auditRepository.insertAuditEvent(
        principal.id(), intent.merchantId(), "payment.webhook.redelivered", ENTITY_TYPE, eventId);
    return currentView(intentId, eventId);
  }

  @Transactional
  public WebhookDeliveryView resolve(DemoPrincipal principal, String intentId, String eventId, String reason) {
    PaymentIntentView intent = requireOperatorOwning(principal, intentId, eventId);
    if (!outbox.resolve(eventId, principal.id(), reason.trim(), Instant.now(clock))) {
      throw new ApiException(HttpStatus.CONFLICT, "INVALID_WEBHOOK_STATE", "This webhook event cannot be resolved");
    }
    auditRepository.insertAuditEvent(
        principal.id(), intent.merchantId(), "payment.webhook.resolved", ENTITY_TYPE, eventId);
    return currentView(intentId, eventId);
  }

  private PaymentIntentView requireOperatorOwning(DemoPrincipal principal, String intentId, String eventId) {
    PaymentIntentView intent = requireAccessible(intentId, principal);
    if (principal.role() != AppRole.OPERATOR) {
      throw new ApiException(HttpStatus.FORBIDDEN, "ROLE_REQUIRED", "This action requires an elevated role");
    }
    boolean belongs = outbox.find(eventId).map(OutboxRow::intentId).filter(intentId::equals).isPresent();
    if (!belongs) {
      throw new ApiException(HttpStatus.NOT_FOUND, "WEBHOOK_EVENT_NOT_FOUND", "Webhook event was not found");
    }
    return intent;
  }

  private PaymentIntentView requireAccessible(String intentId, DemoPrincipal principal) {
    String merchantScope = principal.role() == AppRole.MERCHANT ? principal.merchantId() : null;
    return paymentRepository.findPayment(intentId, merchantScope)
        .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "PAYMENT_NOT_FOUND", "Payment was not found"));
  }

  private WebhookDeliveryView currentView(String intentId, String eventId) {
    return outbox.listForIntent(intentId).stream()
        .filter(record -> record.row().eventId().equals(eventId))
        .findFirst().map(WebhookOperationsService::view).orElseThrow();
  }

  private static WebhookDeliveryView view(DeliveryRecord record) {
    OutboxRow row = record.row();
    List<WebhookAttemptView> attempts = record.attempts().stream()
        .map(attempt -> new WebhookAttemptView(attempt.attemptNo(), text(attempt.startedAt()),
            text(attempt.finishedAt()), attempt.outcome(), attempt.errorCode()))
        .toList();
    return new WebhookDeliveryView(row.eventId(), row.eventType(), row.amountMinor(), row.status(),
        text(row.occurredAt()), row.attemptCount(), text(row.nextAttemptAt()), row.lastErrorCode(),
        text(row.deliveredAt()), row.resolvedBy(), row.resolutionNote(), text(row.resolvedAt()), attempts);
  }

  private static String text(Instant value) {
    return value == null ? null : value.toString();
  }
}
