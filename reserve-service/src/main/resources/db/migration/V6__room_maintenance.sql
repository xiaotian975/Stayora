CREATE TABLE room_maintenance (
    id TINYINT NOT NULL PRIMARY KEY,
    state VARCHAR(16) NOT NULL,
    active_namespace VARCHAR(36) NOT NULL,
    rebuild_batch VARCHAR(36) NULL
);
INSERT INTO room_maintenance(id,state,active_namespace) VALUES(1,'RUNNING','');
ALTER TABLE booking_request ADD COLUMN attempt_namespace VARCHAR(36) NOT NULL DEFAULT '';
