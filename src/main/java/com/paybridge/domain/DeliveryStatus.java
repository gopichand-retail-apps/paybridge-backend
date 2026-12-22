package com.paybridge.domain;

/** Delivery states of a webhook outbox event, and the outcomes recorded for each delivery attempt. */
public final class DeliveryStatus {
  public static final String PENDING = "PENDING";
  public static final String DELIVERED = "DELIVERED";
  public static final String FAILED = "FAILED";
  public static final String RESOLVED = "RESOLVED";

  public static final String OUTCOME_DELIVERED = "DELIVERED";
  public static final String OUTCOME_DUPLICATE = "DUPLICATE";
  public static final String OUTCOME_REJECTED = "REJECTED";
  public static final String OUTCOME_ERROR = "ERROR";

  private DeliveryStatus() {}
}
