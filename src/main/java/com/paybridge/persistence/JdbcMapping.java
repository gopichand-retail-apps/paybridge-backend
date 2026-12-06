package com.paybridge.persistence;

import com.paybridge.api.ApiException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.OffsetDateTime;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;

final class JdbcMapping {
  private JdbcMapping() {}

  static long count(JdbcTemplate jdbcTemplate, String sql, Object... parameters) {
    Long result = jdbcTemplate.queryForObject(sql, Long.class, parameters);
    return result == null ? 0 : result;
  }

  static void appendMerchantScope(StringBuilder sql, List<Object> parameters, String merchantId) {
    if (merchantId != null) {
      sql.append(" AND pi.merchant_id = ?");
      parameters.add(merchantId);
    }
  }

  static void requireSingleUpdate(int updated) {
    if (updated != 1) {
      throw new ApiException(
          HttpStatus.CONFLICT,
          "PAYMENT_STATE_CONFLICT",
          "Payment state changed; reload and retry");
    }
  }

  static String timestamp(ResultSet resultSet, String column) throws SQLException {
    Object value = resultSet.getObject(column);
    if (value == null) return null;
    if (value instanceof OffsetDateTime offsetDateTime) return offsetDateTime.toInstant().toString();
    if (value instanceof Timestamp timestamp) return timestamp.toInstant().toString();
    return value.toString();
  }
}
