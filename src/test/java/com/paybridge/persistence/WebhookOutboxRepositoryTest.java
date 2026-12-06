package com.paybridge.persistence;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.paybridge.persistence.WebhookOutboxRepository.AttemptRecord;
import com.paybridge.persistence.WebhookOutboxRepository.Disposition;
import com.paybridge.persistence.WebhookOutboxRepository.OutboxEvent;
import com.paybridge.persistence.WebhookOutboxRepository.OutboxRow;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/**
 * PB-03 persistence against a real H2 file: the V4 to V5 migration, durability across a reopen of the same file,
 * and the atomic steps the delivery service relies on. Nothing here uses the shared in-memory test database.
 */
class WebhookOutboxRepositoryTest {
  private static final String INTENT_ID = "intent-demo-captured";
  private static final Instant OCCURRED_AT = Instant.parse("2026-12-01T10:00:00Z");
  private static final Instant LATER = Instant.parse("2026-12-01T10:05:00Z");

  @TempDir
  Path directory;

  private String url;

  @BeforeEach
  void useAFreshFileDatabase() {
    url = "jdbc:h2:file:" + directory.resolve("paybridge").toString().replace('\\', '/')
        + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE";
  }

  @Test
  void migrationKeepsLegacyRowsAndAllowsTheNewStatusesButNothingElse() {
    DriverManagerDataSource dataSource = dataSource();
    migrate(dataSource, "4");
    JdbcTemplate jdbc = new JdbcTemplate(dataSource);
    jdbc.update("""
        INSERT INTO webhook_outbox (event_id, payment_intent_id, event_type, amount_minor, delivery_status)
        VALUES ('legacy-pending', ?, 'PAYMENT_CAPTURED', 4820, 'PENDING')
        """, INTENT_ID);
    jdbc.update("""
        INSERT INTO webhook_outbox (event_id, payment_intent_id, event_type, amount_minor, delivery_status,
          delivered_at) VALUES ('legacy-delivered', ?, 'PAYMENT_CAPTURED', 100, 'DELIVERED', CURRENT_TIMESTAMP)
        """, INTENT_ID);

    migrate(dataSource, null);

    WebhookOutboxRepository repository = repository(dataSource);
    OutboxRow pending = repository.find("legacy-pending").orElseThrow();
    assertEquals("PENDING", pending.status());
    assertEquals(4820L, pending.amountMinor());
    assertNull(pending.payloadJson());
    assertEquals(0, pending.attemptCount());
    assertEquals(pending.createdAt(), pending.occurredAt());
    assertEquals("DELIVERED", repository.find("legacy-delivered").orElseThrow().status());
    for (String status : List.of("FAILED", "RESOLVED")) {
      jdbc.update("UPDATE webhook_outbox SET delivery_status = ? WHERE event_id = 'legacy-pending'", status);
    }
    assertThrows(DataIntegrityViolationException.class, () -> jdbc.update(
        "UPDATE webhook_outbox SET delivery_status = 'LOST' WHERE event_id = 'legacy-pending'"));
  }

  @Test
  void pendingEventsAndTheirExactBytesSurviveReopeningTheSameFile() {
    String payload = "{\"eventId\":\"evt-restart\",\"eventType\":\"PAYMENT_CAPTURED\",\"intentId\":\""
        + INTENT_ID + "\",\"amountMinor\":4820,\"occurredAt\":\"2026-12-01T10:00:00Z\"}";
    DriverManagerDataSource first = dataSource();
    migrate(first, null);
    WebhookOutboxRepository before = repository(first);
    before.insert(new OutboxEvent("evt-restart", INTENT_ID, "PAYMENT_CAPTURED", 4820, OCCURRED_AT, payload));
    assertEquals(1, before.claimAttempt("evt-restart"));

    DriverManagerDataSource reopened = dataSource();
    migrate(reopened, null);
    WebhookOutboxRepository after = repository(reopened);

    OutboxRow row = after.find("evt-restart").orElseThrow();
    assertEquals("PENDING", row.status());
    assertEquals(payload, row.payloadJson());
    assertEquals(OCCURRED_AT, row.occurredAt());
    assertEquals(1, row.attemptCount());
    assertEquals(List.of("evt-restart"), after.findPendingEventIds(INTENT_ID));
  }

  @Test
  void aPayloadIsMaterializedOnceAndNeverRewritten() {
    DriverManagerDataSource dataSource = dataSource();
    migrate(dataSource, null);
    WebhookOutboxRepository repository = repository(dataSource);
    new JdbcTemplate(dataSource).update("""
        INSERT INTO webhook_outbox (event_id, payment_intent_id, event_type, amount_minor, delivery_status)
        VALUES ('evt-lazy', ?, 'PAYMENT_CAPTURED', 100, 'PENDING')
        """, INTENT_ID);

    assertTrue(repository.materializePayload("evt-lazy", "{\"first\":true}"));
    assertFalse(repository.materializePayload("evt-lazy", "{\"second\":true}"));

    assertEquals("{\"first\":true}", repository.find("evt-lazy").orElseThrow().payloadJson());
  }

  @Test
  void overlappingClaimsReceiveDistinctAttemptNumbers() throws Exception {
    DriverManagerDataSource dataSource = dataSource();
    migrate(dataSource, null);
    WebhookOutboxRepository repository = repository(dataSource);
    repository.insert(event("evt-claim"));

    ExecutorService executor = Executors.newFixedThreadPool(4);
    CountDownLatch start = new CountDownLatch(1);
    try {
      List<Future<Integer>> claims = java.util.stream.IntStream.range(0, 4)
          .mapToObj(index -> executor.submit((Callable<Integer>) () -> {
            start.await(20, TimeUnit.SECONDS);
            return repository.claimAttempt("evt-claim");
          })).toList();
      start.countDown();
      java.util.Set<Integer> numbers = new java.util.TreeSet<>();
      for (Future<Integer> claim : claims) {
        numbers.add(claim.get(30, TimeUnit.SECONDS));
      }
      assertEquals(java.util.Set.of(1, 2, 3, 4), numbers);
    } finally {
      executor.shutdownNow();
    }
    assertEquals(4, repository.find("evt-claim").orElseThrow().attemptCount());
  }

  @Test
  void completingAnAttemptWritesTheHistoryRowAndMovesTheEventInOneStep() {
    DriverManagerDataSource dataSource = dataSource();
    migrate(dataSource, null);
    WebhookOutboxRepository repository = repository(dataSource);
    repository.insert(event("evt-complete"));
    int attemptNo = repository.claimAttempt("evt-complete");
    Instant retryAt = LATER.plusSeconds(30);

    repository.completeAttempt(
        new AttemptRecord("evt-complete", attemptNo, OCCURRED_AT, LATER, "REJECTED", "WEBHOOK_AMOUNT_MISMATCH"),
        new Disposition("PENDING", retryAt));

    OutboxRow row = repository.find("evt-complete").orElseThrow();
    assertEquals("PENDING", row.status());
    assertEquals(retryAt, row.nextAttemptAt());
    assertEquals("WEBHOOK_AMOUNT_MISMATCH", row.lastErrorCode());
    var attempts = repository.attempts("evt-complete");
    assertEquals(1, attempts.size());
    assertEquals("REJECTED", attempts.get(0).outcome());
    assertEquals(OCCURRED_AT, attempts.get(0).startedAt());
    assertEquals(LATER, attempts.get(0).finishedAt());

    repository.completeAttempt(
        new AttemptRecord("evt-complete", 2, LATER, LATER, "DELIVERED", null),
        new Disposition("DELIVERED", null));
    OutboxRow delivered = repository.find("evt-complete").orElseThrow();
    assertEquals("DELIVERED", delivered.status());
    assertNull(delivered.nextAttemptAt());
    assertNull(delivered.lastErrorCode());
    assertEquals(LATER, delivered.deliveredAt());
    assertThrows(DuplicateKeyException.class, () -> repository.completeAttempt(
        new AttemptRecord("evt-complete", 2, LATER, LATER, "DUPLICATE", null),
        new Disposition("DELIVERED", null)));
    assertEquals(2, repository.attempts("evt-complete").size());
  }

  @Test
  void onlyPendingEventsWithAFailedAttemptAndAPastRetryTimeAreDue() {
    DriverManagerDataSource dataSource = dataSource();
    migrate(dataSource, null);
    WebhookOutboxRepository repository = repository(dataSource);
    for (String id : List.of("evt-due-a", "evt-due-b", "evt-future", "evt-fresh", "evt-failed")) {
      repository.insert(event(id));
    }
    failOnce(repository, "evt-due-a", "PENDING", LATER.minusSeconds(60));
    failOnce(repository, "evt-due-b", "PENDING", LATER.minusSeconds(10));
    failOnce(repository, "evt-future", "PENDING", LATER.plusSeconds(60));
    failOnce(repository, "evt-failed", "FAILED", null);

    assertEquals(List.of("evt-due-a", "evt-due-b"), repository.findDueEventIds(LATER, 10));
    assertEquals(List.of("evt-due-a"), repository.findDueEventIds(LATER, 1));
  }

  @Test
  void resolvingRecordsWhoWhenAndWhyAndOnlyWorksOnceOnUnfinishedEvents() {
    DriverManagerDataSource dataSource = dataSource();
    migrate(dataSource, null);
    WebhookOutboxRepository repository = repository(dataSource);
    repository.insert(event("evt-resolve"));
    repository.insert(event("evt-done"));
    repository.completeAttempt(
        new AttemptRecord("evt-done", repository.claimAttempt("evt-done"), LATER, LATER, "DELIVERED", null),
        new Disposition("DELIVERED", null));

    assertTrue(repository.resolve("evt-resolve", "operator-demo-01", "Customer confirmed by phone", LATER));
    assertFalse(repository.resolve("evt-resolve", "operator-demo-02", "Second try", LATER));
    assertFalse(repository.resolve("evt-done", "operator-demo-01", "Already delivered", LATER));

    OutboxRow row = repository.find("evt-resolve").orElseThrow();
    assertEquals("RESOLVED", row.status());
    assertEquals("operator-demo-01", row.resolvedBy());
    assertEquals("Customer confirmed by phone", row.resolutionNote());
    assertEquals(LATER, row.resolvedAt());
    assertNotEquals("RESOLVED", repository.find("evt-done").orElseThrow().status());
  }

  @Test
  void listsEachIntentsEventsOldestFirstWithTheirAttemptsInOrder() {
    DriverManagerDataSource dataSource = dataSource();
    migrate(dataSource, null);
    WebhookOutboxRepository repository = repository(dataSource);
    repository.insert(event("evt-list-1"));
    repository.insert(event("evt-list-2"));
    failOnce(repository, "evt-list-1", "PENDING", LATER);
    repository.completeAttempt(
        new AttemptRecord("evt-list-1", repository.claimAttempt("evt-list-1"), LATER, LATER, "DELIVERED", null),
        new Disposition("DELIVERED", null));

    var listed = repository.listForIntent(INTENT_ID).stream()
        .filter(item -> item.row().eventId().startsWith("evt-list")).toList();

    assertEquals(List.of("evt-list-1", "evt-list-2"), listed.stream().map(item -> item.row().eventId()).toList());
    assertEquals(List.of(1, 2), listed.get(0).attempts().stream().map(item -> item.attemptNo()).toList());
    assertTrue(listed.get(1).attempts().isEmpty());
    assertTrue(repository.listForIntent("intent-without-events").isEmpty());
  }

  private void failOnce(WebhookOutboxRepository repository, String eventId, String status, Instant nextAttemptAt) {
    repository.completeAttempt(
        new AttemptRecord(eventId, repository.claimAttempt(eventId), LATER, LATER, "ERROR", "DELIVERY_ERROR"),
        new Disposition(status, nextAttemptAt));
  }

  private OutboxEvent event(String eventId) {
    String payload = "{\"eventId\":\"" + eventId + "\"}";
    return new OutboxEvent(eventId, INTENT_ID, "PAYMENT_CAPTURED", 4820, OCCURRED_AT, payload);
  }

  private DriverManagerDataSource dataSource() {
    return new DriverManagerDataSource(url, "sa", "");
  }

  private static void migrate(DriverManagerDataSource dataSource, String target) {
    var configuration = Flyway.configure().dataSource(dataSource).locations("classpath:db/migration");
    if (target != null) configuration.target(target);
    configuration.load().migrate();
  }

  private static WebhookOutboxRepository repository(DriverManagerDataSource dataSource) {
    return new WebhookOutboxRepository(new JdbcTemplate(dataSource), new DataSourceTransactionManager(dataSource));
  }
}
