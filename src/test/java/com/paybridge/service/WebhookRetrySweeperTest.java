package com.paybridge.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

class WebhookRetrySweeperTest {
  private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
      .withUserConfiguration(WebhookRetrySweeper.class)
      .withBean(WebhookDeliveryService.class, () -> mock(WebhookDeliveryService.class));

  @Test
  void eachRunHandlesOneBoundedBatchThroughTheDeliveryService() {
    WebhookDeliveryService delivery = mock(WebhookDeliveryService.class);

    new WebhookRetrySweeper(delivery).sweep();

    verify(delivery).sweepDue();
  }

  @Test
  void theSweeperExistsOnlyWhenItIsSwitchedOn() {
    contextRunner.withPropertyValues("paybridge.webhook.sweep.enabled=true")
        .run(context -> assertEquals(1, context.getBeansOfType(WebhookRetrySweeper.class).size()));
    contextRunner.withPropertyValues("paybridge.webhook.sweep.enabled=false")
        .run(context -> assertEquals(0, context.getBeansOfType(WebhookRetrySweeper.class).size()));
    contextRunner.run(context -> assertEquals(0, context.getBeansOfType(WebhookRetrySweeper.class).size()));
  }
}
