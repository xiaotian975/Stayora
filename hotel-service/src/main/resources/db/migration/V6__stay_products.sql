ALTER TABLE room_type
    ADD COLUMN max_guests INT NOT NULL DEFAULT 2,
    ADD COLUMN hourly_price_minor BIGINT NOT NULL DEFAULT 0,
    ADD COLUMN package_price_minor BIGINT NOT NULL DEFAULT 0,
    ADD COLUMN package_name VARCHAR(100) NOT NULL DEFAULT '',
    ADD COLUMN package_description VARCHAR(500) NOT NULL DEFAULT '';
