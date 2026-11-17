CREATE TABLE hotel (
    id BIGINT PRIMARY KEY,
    name VARCHAR(120) NOT NULL,
    latitude DECIMAL(9,6) NOT NULL,
    longitude DECIMAL(9,6) NOT NULL,
    tags VARCHAR(255) NOT NULL DEFAULT '',
    enabled BOOLEAN NOT NULL DEFAULT TRUE,
    CHECK (latitude BETWEEN -90 AND 90),
    CHECK (longitude BETWEEN -180 AND 180)
) ENGINE=InnoDB;

CREATE TABLE room_type (
    id BIGINT PRIMARY KEY,
    hotel_id BIGINT NOT NULL,
    name VARCHAR(100) NOT NULL,
    price_minor BIGINT NOT NULL,
    enabled BOOLEAN NOT NULL DEFAULT TRUE,
    catalog_version BIGINT NOT NULL DEFAULT 1,
    UNIQUE KEY uq_hotel_room_type (hotel_id, id),
    FOREIGN KEY (hotel_id) REFERENCES hotel(id),
    CHECK (price_minor > 0)
) ENGINE=InnoDB;

CREATE TABLE room (
    id BIGINT PRIMARY KEY,
    hotel_id BIGINT NOT NULL,
    room_type_id BIGINT NOT NULL,
    room_number VARCHAR(32) NOT NULL,
    enabled BOOLEAN NOT NULL DEFAULT TRUE,
    UNIQUE KEY uq_hotel_room_number (hotel_id, room_number),
    FOREIGN KEY (hotel_id, room_type_id) REFERENCES room_type(hotel_id, id)
) ENGINE=InnoDB;
