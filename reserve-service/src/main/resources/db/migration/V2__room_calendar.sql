CREATE TABLE room_type_directory (
    id BIGINT PRIMARY KEY,
    hotel_id BIGINT NOT NULL,
    catalog_version BIGINT NOT NULL,
    price_minor BIGINT NOT NULL,
    enabled BOOLEAN NOT NULL,
    UNIQUE KEY uq_directory_hotel_type (hotel_id, id),
    CHECK (price_minor > 0)
) ENGINE=InnoDB;

CREATE TABLE room_directory (
    id BIGINT PRIMARY KEY,
    hotel_id BIGINT NOT NULL,
    room_type_id BIGINT NOT NULL,
    room_number VARCHAR(32) NOT NULL,
    enabled BOOLEAN NOT NULL,
    UNIQUE KEY uq_directory_hotel_room_number (hotel_id, room_number),
    FOREIGN KEY (hotel_id, room_type_id) REFERENCES room_type_directory(hotel_id, id)
) ENGINE=InnoDB;

CREATE TABLE room_guard (
    room_id BIGINT PRIMARY KEY,
    FOREIGN KEY (room_id) REFERENCES room_directory(id)
) ENGINE=InnoDB;

CREATE TABLE room_occupancy (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    room_id BIGINT NOT NULL,
    start_ms BIGINT NOT NULL,
    end_ms BIGINT NOT NULL,
    active BOOLEAN NOT NULL DEFAULT TRUE,
    seed_key VARCHAR(100) UNIQUE,
    INDEX ix_occupancy_lookup (room_id, active, start_ms, end_ms),
    FOREIGN KEY (room_id) REFERENCES room_directory(id),
    CHECK (start_ms < end_ms)
) ENGINE=InnoDB;
