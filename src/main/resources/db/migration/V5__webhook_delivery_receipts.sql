-- PB-03: immutable webhook bodies, attempt history, bounded retry and manual resolution.
--
-- webhook_outbox is rebuilt rather than altered because V1 declared its status CHECK without a name, and H2 and
-- PostgreSQL generate different names for it, so no single statement can drop it on both. Every V4 column and row
-- is copied, and every new column is nullable or defaulted, so the previous release can still insert PENDING rows.
-- Legacy PENDING rows get occurred_at = created_at and no payload_json: the service serializes their body exactly
-- once on first delivery and never rewrites it (SQL cannot produce the same ISO instant text on both engines).

CREATE TABLE webhook_outbox_v5 (
  event_id VARCHAR(36) NOT NULL,
  payment_intent_id VARCHAR(36) NOT NULL REFERENCES payment_intents(id),
  event_type VARCHAR(32) NOT NULL,
  amount_minor BIGINT NOT NULL CHECK (amount_minor > 0),
  delivery_status VARCHAR(16) NOT NULL CHECK (delivery_status IN ('PENDING', 'DELIVERED', 'FAILED', 'RESOLVED')),
  created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
  delivered_at TIMESTAMP WITH TIME ZONE,
  payload_json VARCHAR(2048),
  occurred_at TIMESTAMP WITH TIME ZONE,
  attempt_count INTEGER NOT NULL DEFAULT 0 CHECK (attempt_count >= 0),
  next_attempt_at TIMESTAMP WITH TIME ZONE,
  last_error_code VARCHAR(48),
  resolved_by VARCHAR(64),
  resolution_note VARCHAR(160),
  resolved_at TIMESTAMP WITH TIME ZONE,
  CONSTRAINT pk_webhook_outbox PRIMARY KEY (event_id)
);

INSERT INTO webhook_outbox_v5 (
  event_id, payment_intent_id, event_type, amount_minor, delivery_status, created_at, delivered_at, occurred_at
)
SELECT event_id, payment_intent_id, event_type, amount_minor, delivery_status, created_at, delivered_at, created_at
FROM webhook_outbox;

DROP TABLE webhook_outbox;

ALTER TABLE webhook_outbox_v5 RENAME TO webhook_outbox;

CREATE INDEX idx_webhook_outbox_pending ON webhook_outbox (delivery_status, created_at);
CREATE INDEX idx_webhook_outbox_due ON webhook_outbox (delivery_status, next_attempt_at);
CREATE INDEX idx_webhook_outbox_intent ON webhook_outbox (payment_intent_id, created_at);

CREATE TABLE webhook_delivery_attempts (
  id VARCHAR(36) NOT NULL,
  event_id VARCHAR(36) NOT NULL REFERENCES webhook_outbox(event_id),
  attempt_no INTEGER NOT NULL CHECK (attempt_no > 0),
  started_at TIMESTAMP WITH TIME ZONE NOT NULL,
  finished_at TIMESTAMP WITH TIME ZONE,
  outcome VARCHAR(16) NOT NULL CHECK (outcome IN ('DELIVERED', 'DUPLICATE', 'REJECTED', 'ERROR')),
  error_code VARCHAR(48),
  CONSTRAINT pk_webhook_delivery_attempts PRIMARY KEY (id),
  CONSTRAINT uq_webhook_delivery_attempt UNIQUE (event_id, attempt_no)
);
