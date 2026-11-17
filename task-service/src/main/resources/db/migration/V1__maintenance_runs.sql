CREATE TABLE maintenance_run (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    batch_id CHAR(36) CHARACTER SET ascii NOT NULL,
    target VARCHAR(20) CHARACTER SET ascii NOT NULL,
    state VARCHAR(16) CHARACTER SET ascii NOT NULL,
    detail VARCHAR(500) NOT NULL,
    created_ms BIGINT NOT NULL,
    UNIQUE KEY uq_run_target (batch_id,target),
    KEY ix_maintenance_state (state,id)
) ENGINE=InnoDB;
