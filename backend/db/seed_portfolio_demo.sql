-- SeatLock Portfolio Demo Seed Data
-- Adds 3 realistic demo events and 52 AVAILABLE demo seats.
-- Intentionally creates ZERO fake customer bookings.

INSERT INTO events (id, title, language, location, date) VALUES
    (1, 'Inception - IMAX Screening', 'English', 'Mumbai IMAX Dome', '2026-12-20'),
    (2, 'Coldplay Live Tribute Night', 'English', 'Bengaluru Open Arena', '2026-12-25'),
    (3, 'Interstellar Philharmonic Live', 'English', 'Delhi Symphony Hall', '2026-12-30');

-- Event 1: 20 seats (A1-A10, B1-B10)
INSERT INTO seats (event_id, seat_number, status) VALUES
    (1, 'A1', 'AVAILABLE'), (1, 'A2', 'AVAILABLE'), (1, 'A3', 'AVAILABLE'), (1, 'A4', 'AVAILABLE'), (1, 'A5', 'AVAILABLE'),
    (1, 'A6', 'AVAILABLE'), (1, 'A7', 'AVAILABLE'), (1, 'A8', 'AVAILABLE'), (1, 'A9', 'AVAILABLE'), (1, 'A10', 'AVAILABLE'),
    (1, 'B1', 'AVAILABLE'), (1, 'B2', 'AVAILABLE'), (1, 'B3', 'AVAILABLE'), (1, 'B4', 'AVAILABLE'), (1, 'B5', 'AVAILABLE'),
    (1, 'B6', 'AVAILABLE'), (1, 'B7', 'AVAILABLE'), (1, 'B8', 'AVAILABLE'), (1, 'B9', 'AVAILABLE'), (1, 'B10', 'AVAILABLE');

-- Event 2: 20 seats (A1-A10, B1-B10)
INSERT INTO seats (event_id, seat_number, status) VALUES
    (2, 'A1', 'AVAILABLE'), (2, 'A2', 'AVAILABLE'), (2, 'A3', 'AVAILABLE'), (2, 'A4', 'AVAILABLE'), (2, 'A5', 'AVAILABLE'),
    (2, 'A6', 'AVAILABLE'), (2, 'A7', 'AVAILABLE'), (2, 'A8', 'AVAILABLE'), (2, 'A9', 'AVAILABLE'), (2, 'A10', 'AVAILABLE'),
    (2, 'B1', 'AVAILABLE'), (2, 'B2', 'AVAILABLE'), (2, 'B3', 'AVAILABLE'), (2, 'B4', 'AVAILABLE'), (2, 'B5', 'AVAILABLE'),
    (2, 'B6', 'AVAILABLE'), (2, 'B7', 'AVAILABLE'), (2, 'B8', 'AVAILABLE'), (2, 'B9', 'AVAILABLE'), (2, 'B10', 'AVAILABLE');

-- Event 3: 12 seats (A1-A6, B1-B6)
INSERT INTO seats (event_id, seat_number, status) VALUES
    (3, 'A1', 'AVAILABLE'), (3, 'A2', 'AVAILABLE'), (3, 'A3', 'AVAILABLE'), (3, 'A4', 'AVAILABLE'), (3, 'A5', 'AVAILABLE'), (3, 'A6', 'AVAILABLE'),
    (3, 'B1', 'AVAILABLE'), (3, 'B2', 'AVAILABLE'), (3, 'B3', 'AVAILABLE'), (3, 'B4', 'AVAILABLE'), (3, 'B5', 'AVAILABLE'), (3, 'B6', 'AVAILABLE');
