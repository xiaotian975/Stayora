ALTER TABLE orders ADD COLUMN terminal_ms BIGINT NOT NULL DEFAULT 0;
UPDATE orders SET terminal_ms=CAST(UNIX_TIMESTAMP(CURRENT_TIMESTAMP(3))*1000 AS UNSIGNED)
    WHERE status IN ('CANCELLED','CLOSED_TIMEOUT','COMPLETED');
ALTER TABLE orders ADD KEY ix_order_archive (status,terminal_ms,id);

CREATE TABLE order_identity (
    id BIGINT PRIMARY KEY,
    order_no CHAR(36) CHARACTER SET ascii NOT NULL UNIQUE,
    archived BOOLEAN NOT NULL DEFAULT FALSE
) ENGINE=InnoDB;
INSERT INTO order_identity(id,order_no) SELECT id,order_no FROM orders;

ALTER TABLE order_capture_receipt DROP FOREIGN KEY order_capture_receipt_ibfk_1,
    ADD CONSTRAINT fk_capture_identity FOREIGN KEY(order_id) REFERENCES order_identity(id);
ALTER TABLE order_effect DROP FOREIGN KEY order_effect_ibfk_1,
    ADD CONSTRAINT fk_effect_identity FOREIGN KEY(order_id) REFERENCES order_identity(id);
ALTER TABLE room_occupancy DROP FOREIGN KEY fk_occupancy_order,
    ADD CONSTRAINT fk_occupancy_identity FOREIGN KEY(order_id) REFERENCES order_identity(id);

CREATE TABLE orders_history LIKE orders;
CREATE VIEW order_record AS SELECT * FROM orders UNION ALL SELECT * FROM orders_history;
