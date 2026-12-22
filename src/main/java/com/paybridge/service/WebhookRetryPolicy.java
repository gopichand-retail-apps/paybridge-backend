package com.paybridge.service;

import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.DoubleSupplier;
import org.springframework.stereotype.Component;

/**
 * Bounded exponential backoff for webhook redelivery: 30 seconds doubling to at most 30 minutes, at most eight
 * attempts. Jitter keeps between half and all of each delay so a batch of failures does not retry in lockstep.
 */
@Component
public class WebhookRetryPolicy {
  public static final int MAX_ATTEMPTS = 8;
  private static final Duration BASE_DELAY = Duration.ofSeconds(30);
  private static final Duration MAX_DELAY = Duration.ofMinutes(30);

  private final DoubleSupplier jitter;

  public WebhookRetryPolicy() {
    this(() -> ThreadLocalRandom.current().nextDouble());
  }

  WebhookRetryPolicy(DoubleSupplier jitter) {
    this.jitter = jitter;
  }

  /** The wait before the next attempt, or empty when the failed attempt number exhausts the budget. */
  public Optional<Duration> delayAfterFailure(int failedAttemptNo) {
    if (failedAttemptNo >= MAX_ATTEMPTS) return Optional.empty();
    Duration ceiling = ceiling(failedAttemptNo);
    long floorMillis = ceiling.toMillis() / 2;
    long jitterMillis = (long) ((ceiling.toMillis() - floorMillis) * jitter.getAsDouble());
    return Optional.of(Duration.ofMillis(floorMillis + jitterMillis));
  }

  private static Duration ceiling(int failedAttemptNo) {
    Duration delay = BASE_DELAY.multipliedBy(1L << Math.min(failedAttemptNo - 1, 16));
    return delay.compareTo(MAX_DELAY) > 0 ? MAX_DELAY : delay;
  }
}
