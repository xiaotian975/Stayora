ALTER TABLE orders
    ADD COLUMN order_version BIGINT NOT NULL DEFAULT 1,
    ADD COLUMN close_check_after_ms BIGINT NOT NULL DEFAULT 0,
    ADD KEY ix_close_schedule (status,close_check_after_ms,expires_ms,id);

ALTER TABLE user_coupon ADD KEY ix_coupon_expiry (status,expires_ms,id);

ALTER TABLE room_occupancy
    ADD COLUMN reconcile_after_ms BIGINT NOT NULL DEFAULT 0,
    ADD KEY ix_room_reconcile (reconcile_after_ms,id);

CREATE TABLE room_reconcile_result (
    occupancy_id BIGINT PRIMARY KEY,
    batch_id CHAR(36) CHARACTER SET ascii NOT NULL,
    result VARCHAR(24) CHARACTER SET ascii NOT NULL,
    checked_ms BIGINT NOT NULL,
    failures INT NOT NULL DEFAULT 0,
    KEY ix_room_result (result,checked_ms)
) ENGINE=InnoDB;

ALTER TABLE order_effect
    ADD COLUMN next_attempt_ms BIGINT NOT NULL DEFAULT 0,
    ADD COLUMN attempts INT NOT NULL DEFAULT 0,
    ADD COLUMN last_error VARCHAR(500),
    ADD KEY ix_effect_retry (done,next_attempt_ms,id);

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
