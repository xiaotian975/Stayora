CREATE TABLE draw_activity (
    id BIGINT PRIMARY KEY,
    prize_code VARCHAR(32) CHARACTER SET ascii NOT NULL,
    initial_stock INT NOT NULL,
    available_stock INT NOT NULL,
    stock_version BIGINT NOT NULL DEFAULT 0,
    CHECK (available_stock BETWEEN 0 AND initial_stock)
) ENGINE=InnoDB;

INSERT INTO draw_activity(id,prize_code,initial_stock,available_stock) VALUES(1,'STAYORA_REWARD',10,10);

CREATE TABLE draw_order (
    order_no CHAR(36) CHARACTER SET ascii PRIMARY KEY,
    user_id BIGINT NOT NULL,
    order_version BIGINT NOT NULL,
    status VARCHAR(16) CHARACTER SET ascii NOT NULL
) ENGINE=InnoDB;

CREATE TABLE draw_attempt (
    order_no CHAR(36) CHARACTER SET ascii NOT NULL,
    activity_id BIGINT NOT NULL,
    token CHAR(36) CHARACTER SET ascii NOT NULL UNIQUE,
    candidate BOOLEAN NOT NULL,
    result VARCHAR(16) CHARACTER SET ascii NOT NULL,
    next_attempt_ms BIGINT NOT NULL,
    PRIMARY KEY(order_no,activity_id),
    KEY ix_retry_draw (result,next_attempt_ms,order_no),
    FOREIGN KEY(order_no) REFERENCES draw_order(order_no),
    FOREIGN KEY(activity_id) REFERENCES draw_activity(id)
) ENGINE=InnoDB;

CREATE TABLE prize_ledger (
    activity_id BIGINT NOT NULL,
    order_no CHAR(36) CHARACTER SET ascii NOT NULL,
    operation VARCHAR(12) CHARACTER SET ascii NOT NULL,
    delta INT NOT NULL,
    PRIMARY KEY(activity_id,order_no,operation),
    FOREIGN KEY(order_no,activity_id) REFERENCES draw_attempt(order_no,activity_id)
) ENGINE=InnoDB;
