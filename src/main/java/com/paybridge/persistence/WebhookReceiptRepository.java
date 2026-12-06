package com.paybridge.persistence;

import com.paybridge.api.ApiDtos.ProviderWebhookPayload;
import com.paybridge.api.ApiDtos.WebhookEventView;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** Persistence for verified webhook receipts ({@code webhook_events}) and pending outbox checks. */
@Repository
public class WebhookReceiptRepository {
  private final JdbcTemplate jdbcTemplate;

  public WebhookReceiptRepository(JdbcTemplate jdbcTemplate) {
    this.jdbcTemplate = jdbcTemplate;
  }

  public Optional<String> findWebhookHash(String eventId) {
    return jdbcTemplate.query(
        "SELECT payload_hash FROM webhook_events WHERE event_id = ?",
        (resultSet, rowNumber) -> resultSet.getString("payload_hash"), eventId).stream().findFirst();
  }

  /** Inserts the receipt unless one exists for this event id; true only for the caller that created it. */
  public boolean insertWebhook(ProviderWebhookPayload payload, String payloadHash) {
    return jdbcTemplate.update("""
        INSERT INTO webhook_events (
          event_id, payment_intent_id, event_type, amount_minor, payload_hash, signature_verified
        ) VALUES (?, ?, ?, ?, ?, TRUE)
        ON CONFLICT DO NOTHING
        """, payload.eventId(), payload.intentId(), payload.eventType(), payload.amountMinor(), payloadHash) == 1;
  }

  public long sumWebhookAmount(String intentId, String eventType) {
    Long total = jdbcTemplate.queryForObject("""
        SELECT COALESCE(SUM(amount_minor), 0) FROM webhook_events
        WHERE payment_intent_id = ? AND event_type = ?
        """, Long.class, intentId, eventType);
    return total == null ? 0 : total;
  }

  public long countPendingWebhooks(String intentId) {
    Long count = jdbcTemplate.queryForObject("""
        SELECT COUNT(*) FROM webhook_outbox
        WHERE payment_intent_id = ? AND delivery_status = 'PENDING'
        """, Long.class, intentId);
    return count == null ? 0 : count;
  }

  public List<WebhookEventView> findWebhookEvents(String merchantId, String intentId, int limit) {
    StringBuilder sql = new StringBuilder("""
        SELECT we.event_id, we.payment_intent_id, we.event_type, we.amount_minor,
          we.signature_verified, we.received_at
        FROM webhook_events we JOIN payment_intents pi ON pi.id = we.payment_intent_id
        WHERE 1 = 1
        """);
    List<Object> parameters = new ArrayList<>();
    if (merchantId != null) {
      sql.append(" AND pi.merchant_id = ?");
      parameters.add(merchantId);
    }
    if (intentId != null) {
      sql.append(" AND we.payment_intent_id = ?");
      parameters.add(intentId);
    }
    sql.append(" ORDER BY we.received_at DESC LIMIT ?");
    parameters.add(limit);
    return jdbcTemplate.query(sql.toString(), (resultSet, rowNumber) -> new WebhookEventView(
        resultSet.getString("event_id"),
        resultSet.getString("payment_intent_id"),
        resultSet.getString("event_type"),
        resultSet.getLong("amount_minor"),
        resultSet.getBoolean("signature_verified"),
        JdbcMapping.timestamp(resultSet, "received_at")), parameters.toArray());
  }
}
