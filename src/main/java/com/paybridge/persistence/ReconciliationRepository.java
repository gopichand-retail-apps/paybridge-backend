package com.paybridge.persistence;

import com.paybridge.api.ApiDtos.ReconciliationView;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** Persistence for payment reconciliation runs ({@code reconciliations}). */
@Repository
public class ReconciliationRepository {
  private final JdbcTemplate jdbcTemplate;

  public ReconciliationRepository(JdbcTemplate jdbcTemplate) {
    this.jdbcTemplate = jdbcTemplate;
  }

  public String insertReconciliation(
      String intentId,
      long expectedCaptured,
      long observedCaptured,
      long expectedRefunded,
      long observedRefunded,
      String result) {
    String reconciliationId = UUID.randomUUID().toString();
    jdbcTemplate.update("""
        INSERT INTO reconciliations (
          id, payment_intent_id, expected_captured_minor, observed_captured_minor,
          expected_refunded_minor, observed_refunded_minor, result
        ) VALUES (?, ?, ?, ?, ?, ?, ?)
        """, reconciliationId, intentId, expectedCaptured, observedCaptured,
        expectedRefunded, observedRefunded, result);
    return reconciliationId;
  }

  public Optional<ReconciliationView> findReconciliation(String reconciliationId) {
    return jdbcTemplate.query("""
        SELECT id, payment_intent_id, expected_captured_minor, observed_captured_minor,
          expected_refunded_minor, observed_refunded_minor, result, reconciled_at
        FROM reconciliations WHERE id = ?
        """, (resultSet, rowNumber) -> new ReconciliationView(
        resultSet.getString("id"),
        resultSet.getString("payment_intent_id"),
        resultSet.getLong("expected_captured_minor"),
        resultSet.getLong("observed_captured_minor"),
        resultSet.getLong("expected_refunded_minor"),
        resultSet.getLong("observed_refunded_minor"),
        resultSet.getString("result"),
        JdbcMapping.timestamp(resultSet, "reconciled_at")), reconciliationId).stream().findFirst();
  }

  public List<ReconciliationView> findReconciliations(String merchantId, int limit) {
    StringBuilder sql = new StringBuilder("""
        SELECT r.id, r.payment_intent_id, r.expected_captured_minor, r.observed_captured_minor,
          r.expected_refunded_minor, r.observed_refunded_minor, r.result, r.reconciled_at
        FROM reconciliations r JOIN payment_intents pi ON pi.id = r.payment_intent_id
        WHERE 1 = 1
        """);
    List<Object> parameters = new ArrayList<>();
    if (merchantId != null) {
      sql.append(" AND pi.merchant_id = ?");
      parameters.add(merchantId);
    }
    sql.append(" ORDER BY r.reconciled_at DESC LIMIT ?");
    parameters.add(limit);
    return jdbcTemplate.query(sql.toString(), (resultSet, rowNumber) -> new ReconciliationView(
        resultSet.getString("id"),
        resultSet.getString("payment_intent_id"),
        resultSet.getLong("expected_captured_minor"),
        resultSet.getLong("observed_captured_minor"),
        resultSet.getLong("expected_refunded_minor"),
        resultSet.getLong("observed_refunded_minor"),
        resultSet.getString("result"),
        JdbcMapping.timestamp(resultSet, "reconciled_at")), parameters.toArray());
  }
}
