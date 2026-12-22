package com.paybridge.persistence;

import com.paybridge.domain.DeliveryStatus;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Outbox rows, their immutable bodies, and the attempt history for PB-03 webhook delivery. */
@Repository
public class WebhookOutboxRepository {
  private static final String OUTBOX_COLUMNS = """
      event_id, payment_intent_id, event_type, amount_minor, delivery_status, payload_json, occurred_at, created_at,
      delivered_at, attempt_count, next_attempt_at, last_error_code, resolved_by, resolution_note, resolved_at
      """;

  private final JdbcTemplate jdbcTemplate;
  private final TransactionTemplate transaction;

  public WebhookOutboxRepository(JdbcTemplate jdbcTemplate, PlatformTransactionManager transactionManager) {
    this.jdbcTemplate = jdbcTemplate;
    this.transaction = new TransactionTemplate(transactionManager);
  }

  public void insert(OutboxEvent event) {
    jdbcTemplate.update("""
        INSERT INTO webhook_outbox (
          event_id, payment_intent_id, event_type, amount_minor, delivery_status, payload_json, occurred_at
        ) VALUES (?, ?, ?, ?, 'PENDING', ?, ?)
        """, event.eventId(), event.intentId(), event.eventType(), event.amountMinor(), event.payloadJson(),
        utc(event.occurredAt()));
  }

  public Optional<OutboxRow> find(String eventId) {
    return jdbcTemplate.query(
        "SELECT " + OUTBOX_COLUMNS + " FROM webhook_outbox WHERE event_id = ?",
        (resultSet, rowNumber) -> row(resultSet), eventId).stream().findFirst();
  }

  public List<String> findPendingEventIds(String intentId) {
    return jdbcTemplate.queryForList("""
        SELECT event_id FROM webhook_outbox WHERE payment_intent_id = ? AND delivery_status = 'PENDING'
        ORDER BY created_at ASC, event_id ASC
        """, String.class, intentId);
  }

  /** Pending events that already failed once and whose scheduled retry time has passed. */
  public List<String> findDueEventIds(Instant now, int limit) {
    return jdbcTemplate.queryForList("""
        SELECT event_id FROM webhook_outbox
        WHERE delivery_status = 'PENDING' AND attempt_count > 0 AND next_attempt_at <= ?
        ORDER BY next_attempt_at ASC, event_id ASC LIMIT ?
        """, String.class, utc(now), limit);
  }

  /** Stores the body for a legacy row once; a body that already exists is never replaced. */
  public boolean materializePayload(String eventId, String payloadJson) {
    return jdbcTemplate.update(
        "UPDATE webhook_outbox SET payload_json = ? WHERE event_id = ? AND payload_json IS NULL",
        payloadJson, eventId) == 1;
  }

  /** Atomically takes the next attempt number, so overlapping deliveries never share one. */
  public int claimAttempt(String eventId) {
    Integer attemptNo = transaction.execute(status -> {
      jdbcTemplate.update("UPDATE webhook_outbox SET attempt_count = attempt_count + 1 WHERE event_id = ?", eventId);
      return jdbcTemplate.queryForObject(
          "SELECT attempt_count FROM webhook_outbox WHERE event_id = ?", Integer.class, eventId);
    });
    return Objects.requireNonNull(attemptNo);
  }

  /** Writes the history row and the event's new state together, or neither. */
  public void completeAttempt(AttemptRecord attempt, Disposition disposition) {
    transaction.executeWithoutResult(status -> {
      jdbcTemplate.update("""
          INSERT INTO webhook_delivery_attempts (id, event_id, attempt_no, started_at, finished_at, outcome, error_code)
          VALUES (?, ?, ?, ?, ?, ?, ?)
          """, UUID.randomUUID().toString(), attempt.eventId(), attempt.attemptNo(), utc(attempt.startedAt()),
          utc(attempt.finishedAt()), attempt.outcome(), attempt.errorCode());
      boolean delivered = DeliveryStatus.DELIVERED.equals(disposition.status());
      jdbcTemplate.update("""
          UPDATE webhook_outbox
          SET delivery_status = ?, next_attempt_at = ?, last_error_code = ?,
            delivered_at = CASE WHEN ? THEN ? ELSE delivered_at END
          WHERE event_id = ? AND delivery_status IN ('PENDING', 'FAILED')
          """, disposition.status(), utc(disposition.nextAttemptAt()), attempt.errorCode(), delivered,
          utc(attempt.finishedAt()), attempt.eventId());
    });
  }

  public boolean resolve(String eventId, String actorId, String note, Instant at) {
    return jdbcTemplate.update("""
        UPDATE webhook_outbox
        SET delivery_status = 'RESOLVED', resolved_by = ?, resolution_note = ?, resolved_at = ?,
          next_attempt_at = NULL
        WHERE event_id = ? AND delivery_status IN ('PENDING', 'FAILED')
        """, actorId, note, utc(at), eventId) == 1;
  }

  public List<AttemptRow> attempts(String eventId) {
    return jdbcTemplate.query("""
        SELECT attempt_no, started_at, finished_at, outcome, error_code
        FROM webhook_delivery_attempts WHERE event_id = ? ORDER BY attempt_no ASC
        """, (resultSet, rowNumber) -> attempt(resultSet), eventId);
  }

  public List<DeliveryRecord> listForIntent(String intentId) {
    List<OutboxRow> rows = jdbcTemplate.query(
        "SELECT " + OUTBOX_COLUMNS + " FROM webhook_outbox WHERE payment_intent_id = ? "
            + "ORDER BY created_at ASC, event_id ASC",
        (resultSet, rowNumber) -> row(resultSet), intentId);
    Map<String, List<AttemptRow>> attempts = new LinkedHashMap<>();
    jdbcTemplate.query("""
        SELECT a.event_id, a.attempt_no, a.started_at, a.finished_at, a.outcome, a.error_code
        FROM webhook_delivery_attempts a JOIN webhook_outbox o ON o.event_id = a.event_id
        WHERE o.payment_intent_id = ? ORDER BY a.event_id ASC, a.attempt_no ASC
        """, resultSet -> {
          attempts.computeIfAbsent(resultSet.getString("event_id"), key -> new ArrayList<>())
              .add(attempt(resultSet));
        }, intentId);
    return rows.stream()
        .map(row -> new DeliveryRecord(row, attempts.getOrDefault(row.eventId(), List.of())))
        .toList();
  }

  private static OutboxRow row(ResultSet resultSet) throws SQLException {
    return new OutboxRow(
        resultSet.getString("event_id"),
        resultSet.getString("payment_intent_id"),
        resultSet.getString("event_type"),
        resultSet.getLong("amount_minor"),
        resultSet.getString("delivery_status"),
        resultSet.getString("payload_json"),
        instant(resultSet, "occurred_at"),
        instant(resultSet, "created_at"),
        instant(resultSet, "delivered_at"),
        resultSet.getInt("attempt_count"),
        instant(resultSet, "next_attempt_at"),
        resultSet.getString("last_error_code"),
        resultSet.getString("resolved_by"),
        resultSet.getString("resolution_note"),
        instant(resultSet, "resolved_at"));
  }

  private static AttemptRow attempt(ResultSet resultSet) throws SQLException {
    return new AttemptRow(
        resultSet.getInt("attempt_no"),
        instant(resultSet, "started_at"),
        instant(resultSet, "finished_at"),
        resultSet.getString("outcome"),
        resultSet.getString("error_code"));
  }

  private static Instant instant(ResultSet resultSet, String column) throws SQLException {
    OffsetDateTime value = resultSet.getObject(column, OffsetDateTime.class);
    return value == null ? null : value.toInstant();
  }

  private static OffsetDateTime utc(Instant value) {
    return value == null ? null : OffsetDateTime.ofInstant(value, ZoneOffset.UTC);
  }

  public record OutboxEvent(
      String eventId, String intentId, String eventType, long amountMinor, Instant occurredAt, String payloadJson) {}

  public record OutboxRow(
      String eventId,
      String intentId,
      String eventType,
      long amountMinor,
      String status,
      String payloadJson,
      Instant occurredAt,
      Instant createdAt,
      Instant deliveredAt,
      int attemptCount,
      Instant nextAttemptAt,
      String lastErrorCode,
      String resolvedBy,
      String resolutionNote,
      Instant resolvedAt) {}

  public record AttemptRecord(
      String eventId, int attemptNo, Instant startedAt, Instant finishedAt, String outcome, String errorCode) {}

  public record Disposition(String status, Instant nextAttemptAt) {}

  public record AttemptRow(int attemptNo, Instant startedAt, Instant finishedAt, String outcome, String errorCode) {}

  public record DeliveryRecord(OutboxRow row, List<AttemptRow> attempts) {}
}
