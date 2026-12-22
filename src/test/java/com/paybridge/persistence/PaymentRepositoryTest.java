package com.paybridge.persistence;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.sql.ResultSet;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

class PaymentRepositoryTest {
  private JdbcTemplate jdbcTemplate;
  private WebhookReceiptRepository webhookReceiptRepository;

  @BeforeEach
  void setUp() {
    jdbcTemplate = mock(JdbcTemplate.class);
    webhookReceiptRepository = new WebhookReceiptRepository(jdbcTemplate);
  }

  @Test
  void treatsUnexpectedNullAggregateResultsAsZero() {
    when(jdbcTemplate.queryForObject(anyString(), eq(Long.class), any(Object[].class)))
        .thenReturn(null);

    assertEquals(0L, webhookReceiptRepository.sumWebhookAmount("intent-1", "PAYMENT_CAPTURED"));
    assertEquals(0L, webhookReceiptRepository.countPendingWebhooks("intent-1"));
    assertEquals(0L, JdbcMapping.count(jdbcTemplate, "SELECT COUNT(*)"));
  }

  @Test
  void mapsDatabaseTimestampRepresentationsAndNullValues() throws Exception {
    ResultSet resultSet = mock(ResultSet.class);
    OffsetDateTime offsetDateTime = OffsetDateTime.parse("2026-11-01T10:00:00+02:00");
    Timestamp timestamp = Timestamp.from(Instant.parse("2026-11-01T08:00:00Z"));
    List<Object> values = Arrays.asList(null, offsetDateTime, timestamp, "database-time");
    AtomicInteger index = new AtomicInteger();
    when(resultSet.getObject("value")).thenAnswer(invocation -> values.get(index.getAndIncrement()));

    assertNull(JdbcMapping.timestamp(resultSet, "value"));
    assertEquals(offsetDateTime.toInstant().toString(), JdbcMapping.timestamp(resultSet, "value"));
    assertEquals(timestamp.toInstant().toString(), JdbcMapping.timestamp(resultSet, "value"));
    assertEquals("database-time", JdbcMapping.timestamp(resultSet, "value"));
  }
}
