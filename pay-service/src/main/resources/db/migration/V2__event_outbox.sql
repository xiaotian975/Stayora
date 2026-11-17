ALTER TABLE payment_capture ADD COLUMN outbox_event_id CHAR(36) CHARACTER SET ascii UNIQUE;
ALTER TABLE provider_charge
    ADD COLUMN next_check_ms BIGINT NOT NULL DEFAULT 0,
    ADD COLUMN reconciliation VARCHAR(24) CHARACTER SET ascii NOT NULL DEFAULT 'PENDING',
    ADD COLUMN reconcile_batch CHAR(36) CHARACTER SET ascii,
    ADD COLUMN reconcile_attempts INT NOT NULL DEFAULT 0,
    ADD COLUMN reconcile_error VARCHAR(500),
    ADD KEY ix_provider_reconcile (reconciliation,next_check_ms,trade_no);

CREATE TABLE outbox_event (
    event_id CHAR(36) CHARACTER SET ascii PRIMARY KEY,
    event_type VARCHAR(48) CHARACTER SET ascii NOT NULL,
    aggregate_id VARCHAR(80) CHARACTER SET ascii NOT NULL,
    schema_version INT NOT NULL,
    payload TEXT NOT NULL,
    trace_id VARCHAR(128) NOT NULL,
    created_ms BIGINT NOT NULL,
    status VARCHAR(16) CHARACTER SET ascii NOT NULL DEFAULT 'PENDING',
    next_retry_ms BIGINT NOT NULL,
    attempt_count INT NOT NULL DEFAULT 0,
    lease_until_ms BIGINT,
    lease_token CHAR(36) CHARACTER SET ascii,
    delay_level INT NOT NULL DEFAULT 0,
    last_error VARCHAR(500),
    KEY ix_outbox_due (status,next_retry_ms,event_id),
    KEY ix_outbox_aggregate (aggregate_id,created_ms,event_id)
) ENGINE=InnoDB;

CREATE TABLE event_consumption (
    consumer_name VARCHAR(64) CHARACTER SET ascii NOT NULL,
    event_id CHAR(36) CHARACTER SET ascii NOT NULL,
    claim_token CHAR(36) CHARACTER SET ascii NOT NULL,
    aggregate_id VARCHAR(80) CHARACTER SET ascii NOT NULL,
    consumed_ms BIGINT NOT NULL,
    PRIMARY KEY(consumer_name,event_id),
    KEY ix_consume_aggregate (aggregate_id,event_id)
) ENGINE=InnoDB;

CREATE TABLE event_consume_failure (
    consumer_name VARCHAR(64) CHARACTER SET ascii NOT NULL,
    event_id CHAR(36) CHARACTER SET ascii NOT NULL,
    aggregate_id VARCHAR(80) CHARACTER SET ascii NOT NULL,
    last_error VARCHAR(500) NOT NULL,
    updated_ms BIGINT NOT NULL,
    PRIMARY KEY(consumer_name,event_id)
) ENGINE=InnoDB;
