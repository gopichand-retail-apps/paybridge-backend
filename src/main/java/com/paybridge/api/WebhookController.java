package com.paybridge.api;

import com.paybridge.api.ApiDtos.ResolveWebhookRequest;
import com.paybridge.api.ApiDtos.WebhookAck;
import com.paybridge.api.ApiDtos.WebhookDeliveryDetailResponse;
import com.paybridge.api.ApiDtos.WebhookDeliveryListResponse;
import com.paybridge.api.ApiDtos.WebhookEventsResponse;
import com.paybridge.domain.DemoPrincipal;
import com.paybridge.service.PaymentApplicationService;
import com.paybridge.service.WebhookOperationsService;
import com.paybridge.service.WebhookReceiverService;
import jakarta.validation.Valid;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1")
public class WebhookController {
  private final PaymentApplicationService paymentService;
  private final WebhookReceiverService receiverService;
  private final WebhookOperationsService operationsService;

  public WebhookController(
      PaymentApplicationService paymentService,
      WebhookReceiverService receiverService,
      WebhookOperationsService operationsService) {
    this.paymentService = paymentService;
    this.receiverService = receiverService;
    this.operationsService = operationsService;
  }

  @GetMapping("/webhook-events")
  public WebhookEventsResponse webhookEvents(
      @AuthenticationPrincipal DemoPrincipal principal,
      @RequestParam(required = false) String intentId,
      @RequestParam(defaultValue = "50") int limit) {
    return new WebhookEventsResponse(paymentService.webhookEvents(principal, intentId, limit));
  }

  @GetMapping("/payment-intents/{intentId}/webhook-deliveries")
  public WebhookDeliveryListResponse deliveries(
      @AuthenticationPrincipal DemoPrincipal principal,
      @PathVariable String intentId) {
    return new WebhookDeliveryListResponse(operationsService.deliveries(principal, intentId));
  }

  @PostMapping("/payment-intents/{intentId}/webhook-deliveries/{eventId}/redeliver")
  public WebhookDeliveryDetailResponse redeliver(
      @AuthenticationPrincipal DemoPrincipal principal,
      @PathVariable String intentId,
      @PathVariable String eventId) {
    return new WebhookDeliveryDetailResponse(operationsService.redeliver(principal, intentId, eventId));
  }

  @PostMapping("/payment-intents/{intentId}/webhook-deliveries/{eventId}/resolve")
  public WebhookDeliveryDetailResponse resolve(
      @AuthenticationPrincipal DemoPrincipal principal,
      @PathVariable String intentId,
      @PathVariable String eventId,
      @Valid @RequestBody ResolveWebhookRequest request) {
    return new WebhookDeliveryDetailResponse(
        operationsService.resolve(principal, intentId, eventId, request.reason()));
  }

  @PostMapping("/webhooks/receiver")
  public WebhookAck receiveProviderWebhook(
      @RequestBody byte[] rawBody,
      @RequestHeader(value = "PayBridge-Signature", required = false) String signature) {
    return receiverService.receive(rawBody, signature);
  }
}