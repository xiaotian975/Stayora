ALTER TABLE room_type_directory
    ADD COLUMN max_guests INT NOT NULL DEFAULT 2,
    ADD COLUMN hourly_price_minor BIGINT NOT NULL DEFAULT 0,
    ADD COLUMN package_price_minor BIGINT NOT NULL DEFAULT 0,
    ADD COLUMN package_name VARCHAR(100) NOT NULL DEFAULT '',
    ADD COLUMN package_description VARCHAR(500) NOT NULL DEFAULT '';

CREATE TABLE order_stay_detail (
    order_no CHAR(36) CHARACTER SET ascii PRIMARY KEY,
    booking_type VARCHAR(16) CHARACTER SET ascii NOT NULL,
    adults INT NOT NULL,
    children INT NOT NULL,
    package_name VARCHAR(100) NOT NULL DEFAULT '',
    package_description VARCHAR(500) NOT NULL DEFAULT ''
) ENGINE=InnoDB;
