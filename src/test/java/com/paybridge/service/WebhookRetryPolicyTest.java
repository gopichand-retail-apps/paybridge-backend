package com.paybridge.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class WebhookRetryPolicyTest {
  @Test
  void doublesFromThirtySecondsAndCapsAtThirtyMinutesWhenJitterIsAtItsMaximum() {
    WebhookRetryPolicy policy = new WebhookRetryPolicy(() -> 1.0);

    assertEquals(Optional.of(Duration.ofSeconds(30)), policy.delayAfterFailure(1));
    assertEquals(Optional.of(Duration.ofSeconds(60)), policy.delayAfterFailure(2));
    assertEquals(Optional.of(Duration.ofSeconds(120)), policy.delayAfterFailure(3));
    assertEquals(Optional.of(Duration.ofSeconds(240)), policy.delayAfterFailure(4));
    assertEquals(Optional.of(Duration.ofSeconds(480)), policy.delayAfterFailure(5));
    assertEquals(Optional.of(Duration.ofSeconds(960)), policy.delayAfterFailure(6));
    assertEquals(Optional.of(Duration.ofMinutes(30)), policy.delayAfterFailure(7));
  }

  @Test
  void jitterRemovesAtMostHalfOfTheDelayAndNeverExceedsTheCap() {
    WebhookRetryPolicy lowest = new WebhookRetryPolicy(() -> 0.0);
    assertEquals(Optional.of(Duration.ofSeconds(15)), lowest.delayAfterFailure(1));
    assertEquals(Optional.of(Duration.ofMinutes(15)), lowest.delayAfterFailure(7));

    WebhookRetryPolicy random = new WebhookRetryPolicy();
    for (int failedAttempt = 1; failedAttempt < WebhookRetryPolicy.MAX_ATTEMPTS; failedAttempt++) {
      Duration delay = random.delayAfterFailure(failedAttempt).orElseThrow();
      assertTrue(delay.compareTo(Duration.ofSeconds(15)) >= 0 && delay.compareTo(Duration.ofMinutes(30)) <= 0);
    }
  }

  @Test
  void givesUpAfterTheEighthFailedAttempt() {
    WebhookRetryPolicy policy = new WebhookRetryPolicy(() -> 0.5);

    assertEquals(8, WebhookRetryPolicy.MAX_ATTEMPTS);
    assertTrue(policy.delayAfterFailure(7).isPresent());
    assertTrue(policy.delayAfterFailure(8).isEmpty());
    assertTrue(policy.delayAfterFailure(40).isEmpty());
  }
}
