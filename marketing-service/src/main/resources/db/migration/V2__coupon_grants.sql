CREATE TABLE coupon_template (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    room_type_id BIGINT,
    discount_minor BIGINT NOT NULL CHECK (discount_minor > 0),
    validity_hours INT NOT NULL CHECK (validity_hours BETWEEN 1 AND 8760)
) ENGINE=InnoDB;

CREATE TABLE coupon_grant (
    grant_no VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    coupon_code CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL UNIQUE,
    template_id BIGINT NOT NULL,
    user_id BIGINT NOT NULL,
    room_type_id BIGINT,
    discount_minor BIGINT NOT NULL,
    expires_ms BIGINT NOT NULL,
    issued BOOLEAN NOT NULL DEFAULT FALSE,
    FOREIGN KEY (template_id) REFERENCES coupon_template(id)
) ENGINE=InnoDB;
