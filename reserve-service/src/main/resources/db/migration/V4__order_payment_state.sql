ALTER TABLE orders
    ADD COLUMN paid_trade_no CHAR(36) CHARACTER SET ascii UNIQUE,
    ADD COLUMN payment_status VARCHAR(16) CHARACTER SET ascii NOT NULL DEFAULT 'UNPAID',
    ADD COLUMN refund_status VARCHAR(16) CHARACTER SET ascii NOT NULL DEFAULT 'NONE',
    ADD COLUMN settlement_status VARCHAR(16) CHARACTER SET ascii NOT NULL DEFAULT 'NONE';

CREATE TABLE order_capture_receipt (
    trade_no CHAR(36) CHARACTER SET ascii PRIMARY KEY,
    order_id BIGINT NOT NULL,
    disposition VARCHAR(16) CHARACTER SET ascii NOT NULL,
    FOREIGN KEY (order_id) REFERENCES orders(id)
) ENGINE=InnoDB;

CREATE TABLE order_effect (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    order_id BIGINT NOT NULL,
    event_key VARCHAR(96) CHARACTER SET ascii NOT NULL UNIQUE,
    effect_type VARCHAR(24) CHARACTER SET ascii NOT NULL,
    trade_no CHAR(36) CHARACTER SET ascii,
    done BOOLEAN NOT NULL DEFAULT FALSE,
    KEY ix_order_effect_pending (done,id),
    KEY ix_order_effect_order (order_id,effect_type,done),
    FOREIGN KEY (order_id) REFERENCES orders(id)
) ENGINE=InnoDB;
