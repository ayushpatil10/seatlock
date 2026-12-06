-- SeatLock Clean Portfolio Baseline Schema
-- Compatible with Hibernate 7.2 / JPA entities (ddl-auto=validate)
-- Enforce unique logical seats and booking-to-seat/event referential integrity from day 1.

CREATE TABLE IF NOT EXISTS events (
    id INT NOT NULL AUTO_INCREMENT,
    date VARCHAR(255) DEFAULT NULL,
    language VARCHAR(255) DEFAULT NULL,
    location VARCHAR(255) DEFAULT NULL,
    title VARCHAR(255) DEFAULT NULL,
    PRIMARY KEY (id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS seats (
    id INT NOT NULL AUTO_INCREMENT,
    event_id INT NOT NULL,
    seat_number VARCHAR(255) NOT NULL,
    status VARCHAR(255) NOT NULL,
    locked_until DATETIME(6) DEFAULT NULL,
    lock_token VARCHAR(255) DEFAULT NULL,
    PRIMARY KEY (id),
    CONSTRAINT uk_seats_event_seat_number UNIQUE (event_id, seat_number),
    CONSTRAINT fk_seats_event_id FOREIGN KEY (event_id) REFERENCES events(id)
        ON DELETE RESTRICT ON UPDATE RESTRICT
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS bookings (
    id INT NOT NULL AUTO_INCREMENT,
    created_at DATETIME(6) DEFAULT NULL,
    event_id INT NOT NULL,
    seat_id INT NOT NULL,
    status VARCHAR(255) NOT NULL,
    idempotency_key VARCHAR(255) DEFAULT NULL,
    lock_token VARCHAR(255) DEFAULT NULL,
    PRIMARY KEY (id),
    CONSTRAINT uk_bookings_idempotency_key UNIQUE (idempotency_key),
    CONSTRAINT fk_bookings_seat_id FOREIGN KEY (seat_id) REFERENCES seats(id)
        ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_bookings_event_id FOREIGN KEY (event_id) REFERENCES events(id)
        ON DELETE RESTRICT ON UPDATE RESTRICT
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
