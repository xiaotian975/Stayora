CREATE TABLE event_result_check (
    event_id CHAR(36) CHARACTER SET ascii NOT NULL,
    consumer_name VARCHAR(64) CHARACTER SET ascii NOT NULL,
    target_service VARCHAR(16) CHARACTER SET ascii NOT NULL,
    status VARCHAR(24) CHARACTER SET ascii NOT NULL DEFAULT 'PENDING',
    reason VARCHAR(160) NOT NULL DEFAULT '',
    next_check_ms BIGINT NOT NULL,
    checked_ms BIGINT NOT NULL DEFAULT 0,
    attempts INT NOT NULL DEFAULT 0,
    batch_id CHAR(36) CHARACTER SET ascii,
    PRIMARY KEY(event_id,consumer_name),
    KEY ix_event_result_due(next_check_ms,event_id,consumer_name),
    FOREIGN KEY(event_id) REFERENCES outbox_event(event_id) ON DELETE CASCADE
) ENGINE=InnoDB;
CREATE TABLE event_result_cursor (
    id INT PRIMARY KEY,
    until_ms BIGINT NOT NULL,
    after_ms BIGINT NOT NULL DEFAULT -1,
    after_id CHAR(36) CHARACTER SET ascii NOT NULL DEFAULT '',
    complete INT NOT NULL DEFAULT 0
) ENGINE=InnoDB;
INSERT INTO event_result_cursor(id,until_ms) SELECT 1,COALESCE(MAX(created_ms),0) FROM outbox_event;
