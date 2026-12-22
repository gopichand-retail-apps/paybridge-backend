package com.paybridge.persistence;

import com.paybridge.api.ApiDtos.RefundView;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * Persistence for {@code payment_refunds} and the guarded refund balance update on {@code payment_intents}.
 *
 * <p>Callers run {@link #updateRefund} and {@link #insertRefund} inside one {@code @Transactional} service method so
 * the intent row lock taken by {@code updateRefund} stays held while {@code insertRefund} computes
 * {@code remaining_after_minor}.
 */
@Repository
public class RefundRepository {
  private final JdbcTemplate jdbcTemplate;

  public RefundRepository(JdbcTemplate jdbcTemplate) {
    this.jdbcTemplate = jdbcTemplate;
  }

  public boolean updateRefund(String intentId, long refundAmountMinor) {
    int updated = jdbcTemplate.update("""
        UPDATE payment_intents
        SET status = CASE
              WHEN refunded_amount_minor + ? = captured_amount_minor THEN 'REFUNDED'
              ELSE 'PARTIALLY_REFUNDED'
            END,
          refunded_amount_minor = refunded_amount_minor + ?,
          updated_at = CURRENT_TIMESTAMP, version = version + 1
        WHERE id = ? AND status IN ('CAPTURED', 'PARTIALLY_REFUNDED')
          AND captured_amount_minor - refunded_amount_minor >= ?
        """, refundAmountMinor, refundAmountMinor, intentId, refundAmountMinor);
    return updated == 1;
  }

  /**
   * Records a refund after {@link #updateRefund} succeeded in the same transaction. The remaining balance is read
   * from the intent row this transaction already holds locked, so it is exact even when refunds overlap.
   */
  public void insertRefund(String intentId, long amountMinor, String reason, String actorId) {
    jdbcTemplate.update("""
        INSERT INTO payment_refunds (
          id, payment_intent_id, amount_minor, reason, idempotency_key, actor_id, remaining_after_minor
        )
        SELECT ?, pi.id, ?, ?, ?, ?, pi.captured_amount_minor - pi.refunded_amount_minor
        FROM payment_intents pi WHERE pi.id = ?
        """, UUID.randomUUID().toString(), amountMinor, reason, UUID.randomUUID().toString(), actorId, intentId);
  }

  /** Newest first. Ties break on the smaller remaining balance, which is always the later refund. */
  public List<RefundView> findRefunds(String intentId) {
    return jdbcTemplate.query("""
        SELECT r.id, r.payment_intent_id, r.actor_id, r.reason, pi.currency, r.amount_minor,
          r.remaining_after_minor, r.created_at
        FROM payment_refunds r
        JOIN payment_intents pi ON pi.id = r.payment_intent_id
        WHERE r.payment_intent_id = ?
        ORDER BY r.created_at DESC, r.remaining_after_minor ASC NULLS LAST
        """, (resultSet, rowNumber) -> new RefundView(
        resultSet.getString("id"),
        resultSet.getString("payment_intent_id"),
        resultSet.getString("actor_id"),
        null,
        resultSet.getString("reason"),
        resultSet.getString("currency"),
        resultSet.getLong("amount_minor"),
        resultSet.getObject("remaining_after_minor") == null ? null : resultSet.getLong("remaining_after_minor"),
        JdbcMapping.timestamp(resultSet, "created_at")), intentId);
  }
}
