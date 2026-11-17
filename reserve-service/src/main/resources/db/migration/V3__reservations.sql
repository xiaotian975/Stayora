CREATE TABLE booking_request (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    user_id BIGINT NOT NULL,
    request_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    request_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    owner_token CHAR(36) CHARACTER SET ascii NOT NULL,
    status VARCHAR(16) CHARACTER SET ascii NOT NULL,
    hotel_id BIGINT NOT NULL,
    room_type_id BIGINT NOT NULL,
    start_ms BIGINT NOT NULL,
    end_ms BIGINT NOT NULL,
    processing_deadline_ms BIGINT NOT NULL,
    room_id BIGINT,
    attempt_token CHAR(36) CHARACTER SET ascii,
    attempt_deadline_ms BIGINT,
    order_no CHAR(36) CHARACTER SET ascii,
    failure_code VARCHAR(48) CHARACTER SET ascii,
    result_status SMALLINT,
    release_pending BOOLEAN NOT NULL DEFAULT FALSE,
    UNIQUE KEY uq_booking_request (user_id, request_id),
    KEY ix_booking_request_recovery (status, processing_deadline_ms, id),
    KEY ix_booking_attempt_recovery (status, attempt_deadline_ms, id),
    KEY ix_booking_release (release_pending, id),
    CHECK (start_ms < end_ms)
) ENGINE=InnoDB;

CREATE TABLE user_coupon (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    coupon_code VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL UNIQUE,
    user_id BIGINT NOT NULL,
    room_type_id BIGINT,
    discount_minor BIGINT NOT NULL,
    expires_ms BIGINT NOT NULL,
    status VARCHAR(16) CHARACTER SET ascii NOT NULL,
    locked_order_no CHAR(36) CHARACTER SET ascii,
    CHECK (discount_minor > 0)
) ENGINE=InnoDB;

CREATE TABLE orders (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    order_no CHAR(36) CHARACTER SET ascii NOT NULL UNIQUE,
    booking_request_id BIGINT NOT NULL UNIQUE,
    user_id BIGINT NOT NULL,
    hotel_id BIGINT NOT NULL,
    room_type_id BIGINT NOT NULL,
    room_id BIGINT NOT NULL,
    checkin_ms BIGINT NOT NULL,
    checkout_ms BIGINT NOT NULL,
    created_ms BIGINT NOT NULL,
    expires_ms BIGINT NOT NULL,
    original_amount_minor BIGINT NOT NULL,
    discount_minor BIGINT NOT NULL,
    payable_amount_minor BIGINT NOT NULL,
    currency CHAR(3) CHARACTER SET ascii NOT NULL,
    status VARCHAR(24) CHARACTER SET ascii NOT NULL,
    coupon_id BIGINT,
    KEY ix_order_user_created (user_id, created_ms, id),
    KEY ix_order_hotel_type_checkin (hotel_id, room_type_id, checkin_ms),
    KEY ix_order_status_expires (status, expires_ms, id),
    FOREIGN KEY (booking_request_id) REFERENCES booking_request(id),
    FOREIGN KEY (coupon_id) REFERENCES user_coupon(id),
    FOREIGN KEY (room_id) REFERENCES room_directory(id)
) ENGINE=InnoDB;

ALTER TABLE room_occupancy
    ADD COLUMN order_id BIGINT,
    ADD COLUMN attempt_token CHAR(36) CHARACTER SET ascii,
    ADD CONSTRAINT uq_occupancy_order UNIQUE (order_id),
    ADD CONSTRAINT uq_occupancy_attempt UNIQUE (attempt_token),
    ADD CONSTRAINT fk_occupancy_order FOREIGN KEY (order_id) REFERENCES orders(id);
