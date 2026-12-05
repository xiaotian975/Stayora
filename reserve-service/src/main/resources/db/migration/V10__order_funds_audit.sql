CREATE TABLE order_funds_audit (
    order_id BIGINT PRIMARY KEY,
    status VARCHAR(24) CHARACTER SET ascii NOT NULL DEFAULT 'PENDING',
    expected_trade_no CHAR(36) CHARACTER SET ascii,
    reason VARCHAR(200) NOT NULL DEFAULT '',
    checked_ms BIGINT NOT NULL DEFAULT 0,
    next_check_ms BIGINT NOT NULL DEFAULT 0,
    attempts INT NOT NULL DEFAULT 0,
    batch_id VARCHAR(64) CHARACTER SET ascii,
    KEY ix_funds_audit_due(next_check_ms,order_id),
    FOREIGN KEY(order_id) REFERENCES order_identity(id)
) ENGINE=InnoDB;
