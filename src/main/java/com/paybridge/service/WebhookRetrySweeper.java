package com.paybridge.service;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Periodically retries webhook events whose backoff has elapsed. Each run handles one bounded batch. Switch it off
 * with paybridge.webhook.sweep.enabled=false (the test profile does); manual redelivery works either way.
 */
@Component
@EnableScheduling
@ConditionalOnProperty(name = "paybridge.webhook.sweep.enabled", havingValue = "true")
public class WebhookRetrySweeper {
  private final WebhookDeliveryService deliveryService;

  public WebhookRetrySweeper(WebhookDeliveryService deliveryService) {
    this.deliveryService = deliveryService;
  }

  @Scheduled(
      fixedDelayString = "${paybridge.webhook.sweep.interval-ms:15000}",
      initialDelayString = "${paybridge.webhook.sweep.interval-ms:15000}")
  public void sweep() {
    deliveryService.sweepDue();
  }
}
