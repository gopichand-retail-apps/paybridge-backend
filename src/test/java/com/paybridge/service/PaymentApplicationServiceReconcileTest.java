package com.paybridge.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.paybridge.api.ApiDtos.PaymentIntentView;
import com.paybridge.api.ApiDtos.ReconciliationView;
import com.paybridge.api.ApiDtos.RefundHistoryView;
import com.paybridge.api.ApiDtos.RefundView;
import com.paybridge.api.ApiException;
import com.paybridge.domain.AppRole;
import com.paybridge.domain.DemoPrincipal;
import com.paybridge.domain.PaymentStatus;
import com.paybridge.domain.SimulationOutcome;
import com.paybridge.persistence.AuditRepository;
import com.paybridge.persistence.PaymentRepository;
import com.paybridge.persistence.PaymentRepository.ActionIdempotencyRecord;
import com.paybridge.persistence.ReconciliationRepository;
import com.paybridge.persistence.RefundRepository;
import com.paybridge.persistence.WebhookReceiptRepository;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class PaymentApplicationServiceReconcileTest {
  private static final String INTENT_ID = "intent-test-001";
  private static final String KEY = "service-key-001";

  private PaymentRepository repository;
  private RefundRepository refundRepository;
  private WebhookReceiptRepository webhookReceiptRepository;
  private ReconciliationRepository reconciliationRepository;
  private PaymentApplicationService service;

  private final DemoPrincipal merchant =
      new DemoPrincipal("user-merchant-01", "Alex Morgan", AppRole.MERCHANT, "merchant-demo-01");
  private final DemoPrincipal operator =
      new DemoPrincipal("user-operator-01", "Morgan Patel", AppRole.OPERATOR, null);

  @BeforeEach
  void setUp() {
    repository = mock(PaymentRepository.class);
    refundRepository = mock(RefundRepository.class);
    webhookReceiptRepository = mock(WebhookReceiptRepository.class);
    reconciliationRepository = mock(ReconciliationRepository.class);
    AuditRepository auditRepository = mock(AuditRepository.class);
    PaymentProviderSimulator provider = mock(PaymentProviderSimulator.class);
    WebhookDeliveryService webhookDelivery = mock(WebhookDeliveryService.class);
    service = new PaymentApplicationService(
        repository, refundRepository, webhookReceiptRepository, reconciliationRepository, auditRepository,
        provider, webhookDelivery);
    when(repository.findPayment(anyString(), nullable(String.class)))
        .thenReturn(Optional.of(intent(PaymentStatus.CAPTURED, 12500, 2500)));
    when(repository.findActionIdempotency(anyString(), anyString(), anyString())).thenReturn(Optional.empty());
    when(webhookReceiptRepository.sumWebhookAmount(anyString(), anyString())).thenReturn(0L);
    when(webhookReceiptRepository.countPendingWebhooks(anyString())).thenReturn(0L);
    when(reconciliationRepository.insertReconciliation(
        anyString(), anyLong(), anyLong(), anyLong(), anyLong(), anyString()))
        .thenReturn("reconciliation-test-001");
    when(reconciliationRepository.findReconciliation(anyString())).thenReturn(Optional.of(reconciliation("MATCHED")));
  }

  @Test
  void reconcilesMatchedPendingAndMismatchedTotals() {
    when(webhookReceiptRepository.sumWebhookAmount(INTENT_ID, "PAYMENT_CAPTURED")).thenReturn(12500L);
    when(webhookReceiptRepository.sumWebhookAmount(INTENT_ID, "PAYMENT_REFUNDED")).thenReturn(2500L);
    when(reconciliationRepository.findReconciliation("reconciliation-test-001"))
        .thenReturn(Optional.of(reconciliation("MATCHED")));
    assertEquals("MATCHED", service.reconcile(INTENT_ID, KEY, operator).result());

    when(webhookReceiptRepository.countPendingWebhooks(INTENT_ID)).thenReturn(1L);
    when(reconciliationRepository.findReconciliation("reconciliation-test-001"))
        .thenReturn(Optional.of(reconciliation("PENDING")));
    assertEquals("PENDING", service.reconcile(INTENT_ID, "reconcile-key-02", operator).result());

    when(webhookReceiptRepository.countPendingWebhooks(INTENT_ID)).thenReturn(0L);
    when(webhookReceiptRepository.sumWebhookAmount(INTENT_ID, "PAYMENT_CAPTURED")).thenReturn(100L);
    when(reconciliationRepository.findReconciliation("reconciliation-test-001"))
        .thenReturn(Optional.of(reconciliation("MISMATCH")));
    assertEquals("MISMATCH", service.reconcile(INTENT_ID, "reconcile-key-03", operator).result());

    when(webhookReceiptRepository.sumWebhookAmount(INTENT_ID, "PAYMENT_CAPTURED")).thenReturn(12500L);
    when(webhookReceiptRepository.sumWebhookAmount(INTENT_ID, "PAYMENT_REFUNDED")).thenReturn(0L);
    assertEquals("MISMATCH", service.reconcile(INTENT_ID, "reconcile-key-04", operator).result());
  }

  @Test
  void handlesReconciliationReplayConflictsMissingRowsAndRoleDenial() {
    String hash = Hashing.sha256("RECONCILE|" + INTENT_ID);
    when(repository.findActionIdempotency("user-operator-01", "RECONCILE", "reconcile-replay-1"))
        .thenReturn(Optional.of(new ActionIdempotencyRecord(hash, "reconciliation-test-001")));
    assertEquals("MATCHED", service.reconcile(INTENT_ID, "reconcile-replay-1", operator).result());

    when(repository.findActionIdempotency("user-operator-01", "RECONCILE", "reconcile-replay-2"))
        .thenReturn(Optional.of(new ActionIdempotencyRecord("different", "reconciliation-test-001")));
    assertEquals("IDEMPOTENCY_CONFLICT",
        assertThrows(ApiException.class,
            () -> service.reconcile(INTENT_ID, "reconcile-replay-2", operator)).code());

    when(repository.findActionIdempotency("user-operator-01", "RECONCILE", "reconcile-replay-3"))
        .thenReturn(Optional.of(new ActionIdempotencyRecord(hash, "missing-reconciliation")));
    when(reconciliationRepository.findReconciliation("missing-reconciliation")).thenReturn(Optional.empty());
    assertEquals("RECONCILIATION_NOT_FOUND",
        assertThrows(ApiException.class,
            () -> service.reconcile(INTENT_ID, "reconcile-replay-3", operator)).code());
    assertEquals("ROLE_REQUIRED",
        assertThrows(ApiException.class, () -> service.reconcile(INTENT_ID, "reconcile-key-05", merchant)).code());
    assertEquals("IDEMPOTENCY_KEY_REQUIRED",
        assertThrows(ApiException.class, () -> service.reconcile(INTENT_ID, "no", operator)).code());

    when(repository.findActionIdempotency(anyString(), eq("RECONCILE"), eq("reconcile-key-06")))
        .thenReturn(Optional.empty());
    when(reconciliationRepository.findReconciliation("reconciliation-test-001")).thenReturn(Optional.empty());
    assertEquals("RECONCILIATION_UNAVAILABLE",
        assertThrows(ApiException.class,
            () -> service.reconcile(INTENT_ID, "reconcile-key-06", operator)).code());
  }

  @Test
  void refundHistoryResolvesKnownActorsAndLeavesUnknownOrLegacyActorsUnnamed() {
    when(repository.findPayment(INTENT_ID, null))
        .thenReturn(Optional.of(intent(PaymentStatus.PARTIALLY_REFUNDED, 12500, 4000)));
    when(refundRepository.findRefunds(INTENT_ID)).thenReturn(List.of(
        refund("refund-3", "user-operator-01", 1500L, 8500L),
        refund("refund-2", "user-unknown-99", 1000L, 10000L),
        refund("refund-1", null, 1500L, null)));

    RefundHistoryView history = service.refundHistory(INTENT_ID, operator);

    assertEquals(INTENT_ID, history.paymentIntentId());
    assertEquals("USD", history.currency());
    assertEquals(12500, history.capturedAmountMinor());
    assertEquals(4000, history.refundedAmountMinor());
    assertEquals(8500, history.remainingRefundableMinor());
    assertEquals("Morgan Patel", history.refunds().get(0).actorName());
    assertEquals("user-operator-01", history.refunds().get(0).actorId());
    assertNull(history.refunds().get(1).actorName());
    assertEquals("user-unknown-99", history.refunds().get(1).actorId());
    assertNull(history.refunds().get(2).actorId());
    assertNull(history.refunds().get(2).remainingAfterMinor());
  }

  @Test
  void refundHistoryIsScopedToTheCallersMerchant() {
    DemoPrincipal otherMerchant =
        new DemoPrincipal("user-merchant-02", "Casey Rivera", AppRole.MERCHANT, "merchant-demo-02");
    when(repository.findPayment(INTENT_ID, "merchant-demo-02")).thenReturn(Optional.empty());

    assertEquals("PAYMENT_NOT_FOUND",
        assertThrows(ApiException.class, () -> service.refundHistory(INTENT_ID, otherMerchant)).code());
    verify(refundRepository, never()).findRefunds(INTENT_ID);
  }

  private RefundView refund(String id, String actorId, long amountMinor, Long remainingAfterMinor) {
    return new RefundView(id, INTENT_ID, actorId, null, "Synthetic reason", "USD", amountMinor,
        remainingAfterMinor, "2026-10-30T12:00:00Z");
  }

  private PaymentIntentView intent(PaymentStatus status, long captured, long refunded) {
    return new PaymentIntentView(
        INTENT_ID,
        "merchant-demo-01",
        "Northstar Goods",
        12500,
        "USD",
        "Synthetic order",
        status,
        SimulationOutcome.APPROVE,
        captured,
        refunded,
        0,
        null,
        "2026-10-30T12:00:00Z",
        "2026-10-30T12:00:00Z",
        null,
        null);
  }

  private ReconciliationView reconciliation(String result) {
    return new ReconciliationView(
        "reconciliation-test-001",
        INTENT_ID,
        12500,
        12500,
        0,
        0,
        result,
        "2026-10-30T12:00:00Z");
  }
}
