CREATE TABLE payment_order (
    order_no CHAR(36) CHARACTER SET ascii PRIMARY KEY,
    payment_no CHAR(36) CHARACTER SET ascii UNIQUE,
    user_id BIGINT,
    amount_minor BIGINT,
    currency CHAR(3) CHARACTER SET ascii,
    expires_ms BIGINT,
    status VARCHAR(16) CHARACTER SET ascii NOT NULL
) ENGINE=InnoDB;

CREATE TABLE provider_charge (
    trade_no CHAR(36) CHARACTER SET ascii PRIMARY KEY,
    normal_payment_no CHAR(36) CHARACTER SET ascii UNIQUE,
    order_no CHAR(36) CHARACTER SET ascii NOT NULL,
    amount_minor BIGINT NOT NULL,
    currency CHAR(3) CHARACTER SET ascii NOT NULL,
    captured_ms BIGINT NOT NULL,
    FOREIGN KEY (order_no) REFERENCES payment_order(order_no),
    FOREIGN KEY (normal_payment_no) REFERENCES payment_order(payment_no),
    CHECK (amount_minor > 0)
) ENGINE=InnoDB;

CREATE TABLE payment_capture (
    trade_no CHAR(36) CHARACTER SET ascii PRIMARY KEY,
    order_no CHAR(36) CHARACTER SET ascii NOT NULL,
    recorded_ms BIGINT NOT NULL,
    FOREIGN KEY (trade_no) REFERENCES provider_charge(trade_no),
    FOREIGN KEY (order_no) REFERENCES payment_order(order_no)
) ENGINE=InnoDB;

CREATE TABLE payment_refund (
    refund_no CHAR(36) CHARACTER SET ascii PRIMARY KEY,
    trade_no CHAR(36) CHARACTER SET ascii NOT NULL UNIQUE,
    amount_minor BIGINT NOT NULL,
    currency CHAR(3) CHARACTER SET ascii NOT NULL,
    refunded_ms BIGINT NOT NULL,
    FOREIGN KEY (trade_no) REFERENCES payment_capture(trade_no)
) ENGINE=InnoDB;

CREATE TABLE payment_settlement (
    order_no CHAR(36) CHARACTER SET ascii PRIMARY KEY,
    settlement_no CHAR(36) CHARACTER SET ascii NOT NULL UNIQUE,
    trade_no CHAR(36) CHARACTER SET ascii NOT NULL UNIQUE,
    amount_minor BIGINT NOT NULL,
    currency CHAR(3) CHARACTER SET ascii NOT NULL,
    settled_ms BIGINT NOT NULL,
    FOREIGN KEY (order_no) REFERENCES payment_order(order_no),
    FOREIGN KEY (trade_no) REFERENCES payment_capture(trade_no)
) ENGINE=InnoDB;
