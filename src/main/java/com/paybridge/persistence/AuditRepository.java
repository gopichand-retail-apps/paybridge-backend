package com.paybridge.persistence;

import com.paybridge.api.ApiDtos.AuditEventView;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** Persistence for domain audit history ({@code audit_events}). */
@Repository
public class AuditRepository {
  private final JdbcTemplate jdbcTemplate;

  public AuditRepository(JdbcTemplate jdbcTemplate) {
    this.jdbcTemplate = jdbcTemplate;
  }

  public void insertAuditEvent(
      String actorId,
      String merchantId,
      String eventName,
      String entityType,
      String entityId) {
    jdbcTemplate.update("""
        INSERT INTO audit_events (id, actor_id, merchant_id, event_name, entity_type, entity_id)
        VALUES (?, ?, ?, ?, ?, ?)
        """, UUID.randomUUID().toString(), actorId, merchantId, eventName, entityType, entityId);
  }

  public List<AuditEventView> findAuditEvents(String merchantId, int limit) {
    StringBuilder sql = new StringBuilder("""
        SELECT id, actor_id, merchant_id, event_name, entity_type, entity_id, created_at
        FROM audit_events WHERE 1 = 1
        """);
    List<Object> parameters = new ArrayList<>();
    if (merchantId != null) {
      sql.append(" AND merchant_id = ?");
      parameters.add(merchantId);
    }
    sql.append(" ORDER BY created_at DESC LIMIT ?");
    parameters.add(limit);
    return jdbcTemplate.query(sql.toString(), (resultSet, rowNumber) -> new AuditEventView(
        resultSet.getString("id"),
        resultSet.getString("actor_id"),
        resultSet.getString("merchant_id"),
        resultSet.getString("event_name"),
        resultSet.getString("entity_type"),
        resultSet.getString("entity_id"),
        JdbcMapping.timestamp(resultSet, "created_at")), parameters.toArray());
  }
}
