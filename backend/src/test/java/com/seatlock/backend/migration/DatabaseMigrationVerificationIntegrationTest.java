package com.seatlock.backend.migration;

import com.seatlock.backend.BackendApplication;
import com.seatlock.backend.model.Booking;
import com.seatlock.backend.model.Seat;
import com.seatlock.backend.repository.BookingRepository;
import com.seatlock.backend.repository.EventRepository;
import com.seatlock.backend.repository.SeatRepository;
import com.seatlock.backend.service.BookingService;
import com.seatlock.backend.service.SeatService;
import org.junit.jupiter.api.Test;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;
import org.testcontainers.utility.DockerImageName;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Phase 17.6 isolated database migration verification test.
 * Uses a disposable MySQL 8.0.45 Testcontainer (and isolated Redis container for startup checks)
 * and never connects to localhost:3306/seatlock.
 */
@Testcontainers
class DatabaseMigrationVerificationIntegrationTest {

    private static final int MYSQL_ERR_DUP_ENTRY = 1062;
    private static final int MYSQL_ERR_NO_REFERENCED_ROW_2 = 1452;

    @Container
    static final MySQLContainer mysql = new MySQLContainer(DockerImageName.parse("mysql:8.0.45"));

    @Container
    static final GenericContainer<?> redis = new GenericContainer<>(DockerImageName.parse("redis:7.4-alpine"))
            .withExposedPorts(6379);

    private record BookingSnapshot(
            int id,
            int seatId,
            int eventId,
            String status,
            Timestamp createdAt,
            String idempotencyKey,
            String lockToken
    ) {
    }

    @Test
    void verifySafeMigrationPreservesBookingHistoryFlagsConfirmedConflictsAndBootsApp() throws Exception {
        assertTrue(mysql.isRunning(), "Disposable MySQL 8.0.45 container must be running");
        assertTrue(redis.isRunning(), "Disposable Redis container must be running");

        String jdbcUrl = mysql.getJdbcUrl();
        assertIsolatedTestJdbcUrl(jdbcUrl);

        try (Connection conn = DriverManager.getConnection(jdbcUrl, mysql.getUsername(), mysql.getPassword())) {
            // 1. Reproduce pre-PR-#11 schema (no uk_seats_event_seat_number, no fk_bookings_seat_id)
            createLegacySchema(conn);

            // 2. Seed exact representative duplicate dataset:
            //    13 duplicate (event_id, seat_number) groups = 36 seat rows,
            //    15 booking records (11 CONFIRMED across (1,A1)=6, (1,A2)=3, (2,A1)=2 + 4 non-confirmed),
            //    including historical NULL idempotency_key, lock_token, and created_at.
            seedLegacyDuplicateDataset(conn);

            assertEquals(3, queryInt(conn, "SELECT COUNT(*) FROM events"));
            assertEquals(13, queryInt(conn,
                    "SELECT COUNT(*) FROM (SELECT event_id, seat_number FROM seats GROUP BY event_id, seat_number HAVING COUNT(*) > 1) d"));
            assertEquals(36, queryInt(conn, "SELECT COUNT(*) FROM seats"));
            assertEquals(15, queryInt(conn, "SELECT COUNT(*) FROM bookings"));
            assertEquals(11, queryInt(conn, "SELECT COUNT(*) FROM bookings WHERE status = 'CONFIRMED'"));
            assertEquals(6, queryInt(conn,
                    "SELECT COUNT(*) FROM bookings b JOIN seats s ON b.seat_id = s.id WHERE b.status = 'CONFIRMED' AND s.event_id = 1 AND s.seat_number = 'A1'"));
            assertEquals(3, queryInt(conn,
                    "SELECT COUNT(*) FROM bookings b JOIN seats s ON b.seat_id = s.id WHERE b.status = 'CONFIRMED' AND s.event_id = 1 AND s.seat_number = 'A2'"));
            assertEquals(2, queryInt(conn,
                    "SELECT COUNT(*) FROM bookings b JOIN seats s ON b.seat_id = s.id WHERE b.status = 'CONFIRMED' AND s.event_id = 2 AND s.seat_number = 'A1'"));
            assertEquals(14, queryInt(conn,
                    "SELECT COUNT(*) FROM bookings WHERE idempotency_key IS NULL AND lock_token IS NULL"));

            Map<Integer, BookingSnapshot> preMigrationBookings = captureBookingSnapshots(conn);
            assertEquals(15, preMigrationBookings.size());

            // 3. Verify adding uk_seats_event_seat_number directly fails with MySQL error 1062
            SQLException directConstraintEx = assertThrows(SQLException.class, () ->
                    executeSql(conn, "ALTER TABLE seats ADD CONSTRAINT uk_seats_event_seat_number UNIQUE (event_id, seat_number)"));
            assertEquals(MYSQL_ERR_DUP_ENTRY, directConstraintEx.getErrorCode(),
                    "Expected MySQL duplicate entry error 1062, got: " + directConstraintEx.getErrorCode() + " - " + directConstraintEx.getMessage());
            assertEquals("23000", directConstraintEx.getSQLState());

            // 4. Candidate Migration Stage 1:
            //    Create audit/conflict tables, quarantine the 3 multi-confirmed logical seats without resolving them,
            //    and deduplicate ONLY the 10 safe duplicate groups.
            runMigrationStage1SafeGroupsAndConflictQuarantine(conn);

            // Critical business rule checks after Stage 1:
            // - All 11 confirmed bookings remain flagged in confirmed_booking_conflicts as PENDING_OPERATOR_RECONCILIATION
            // - Their original booking seat_id pointers and distinct duplicate seats remain untouched (36 -> 22 seats)
            // - Applying uk_seats_event_seat_number is STILL blocked (1062) until operator reconciliation sign-off
            assertEquals(22, queryInt(conn, "SELECT COUNT(*) FROM seats"));
            assertEquals(15, queryInt(conn, "SELECT COUNT(*) FROM bookings"));
            assertEquals(11, queryInt(conn,
                    "SELECT COUNT(*) FROM confirmed_booking_conflicts WHERE reconciliation_status = 'PENDING_OPERATOR_RECONCILIATION'"));
            assertEquals(3, queryInt(conn,
                    "SELECT COUNT(DISTINCT CONCAT(event_id, ':', seat_number)) FROM confirmed_booking_conflicts"));

            for (BookingSnapshot before : preMigrationBookings.values()) {
                if ("CONFIRMED".equals(before.status())) {
                    int seatIdAfterStage1 = queryInt(conn, "SELECT seat_id FROM bookings WHERE id = " + before.id());
                    assertEquals(before.seatId(), seatIdAfterStage1,
                            "Stage 1 must NEVER silently remap CONFIRMED booking " + before.id());
                }
            }

            SQLException postStage1ConstraintEx = assertThrows(SQLException.class, () ->
                    executeSql(conn, "ALTER TABLE seats ADD CONSTRAINT uk_seats_event_seat_number UNIQUE (event_id, seat_number)"));
            assertEquals(MYSQL_ERR_DUP_ENTRY, postStage1ConstraintEx.getErrorCode());

            // 5. Candidate Migration Stage 2 (simulating explicit operator sign-off to consolidate physical seat rows
            //    while keeping all 11 CONFIRMED bookings intact and explicitly flagged for customer/ops resolution):
            runMigrationStage2OperatorApprovedSeatConsolidation(conn);

            // Verify before/after row counts & clean state
            assertEquals(13, queryInt(conn, "SELECT COUNT(*) FROM seats"));
            assertEquals(15, queryInt(conn, "SELECT COUNT(*) FROM bookings"));
            assertEquals(0, queryInt(conn,
                    "SELECT COUNT(*) FROM (SELECT event_id, seat_number FROM seats GROUP BY event_id, seat_number HAVING COUNT(*) > 1) d"));
            assertEquals(0, queryInt(conn,
                    "SELECT COUNT(*) FROM bookings b LEFT JOIN seats s ON b.seat_id = s.id WHERE s.id IS NULL"),
                    "No orphaned booking references may remain");
            assertEquals(0, queryInt(conn,
                    "SELECT COUNT(*) FROM bookings b JOIN seats s ON b.seat_id = s.id WHERE b.event_id <> s.event_id"),
                    "Every booking must match its canonical seat's event_id");

            // Critical business rule post-Stage 2: conflicts remain explicitly open for customer/ops reconciliation
            assertEquals(11, queryInt(conn,
                    "SELECT COUNT(*) FROM confirmed_booking_conflicts WHERE reconciliation_status = 'CONSOLIDATED_REQUIRES_CUSTOMER_RESOLUTION'"));
            assertEquals(0, queryInt(conn,
                    "SELECT COUNT(*) FROM confirmed_booking_conflicts WHERE reconciliation_status = 'RESOLVED'"));

            // Verify Requirement 6 & 7: exact preservation of booking IDs, statuses, timestamps, keys, lock tokens + full audit trail
            Map<Integer, BookingSnapshot> postMigrationBookings = captureBookingSnapshots(conn);
            assertEquals(preMigrationBookings.keySet(), postMigrationBookings.keySet());
            for (BookingSnapshot before : preMigrationBookings.values()) {
                BookingSnapshot after = postMigrationBookings.get(before.id());
                assertNotNull(after);
                assertEquals(before.eventId(), after.eventId(), "event_id changed for booking " + before.id());
                assertEquals(before.status(), after.status(), "status changed for booking " + before.id());
                assertEquals(before.createdAt(), after.createdAt(), "created_at changed for booking " + before.id());
                assertEquals(before.idempotencyKey(), after.idempotencyKey(), "idempotency_key changed for booking " + before.id());
                assertEquals(before.lockToken(), after.lockToken(), "lock_token changed for booking " + before.id());

                if (before.seatId() != after.seatId()) {
                    int auditMatches = queryInt(conn, String.format(
                            "SELECT COUNT(*) FROM booking_seat_migration_audit WHERE booking_id = %d AND original_seat_id = %d AND canonical_seat_id = %d",
                            before.id(), before.seatId(), after.seatId()));
                    assertEquals(1, auditMatches,
                            "Every modified booking seat_id must have an exact audit trail entry for booking " + before.id());
                }
            }
            int expectedAuditRows = (int) preMigrationBookings.values().stream()
                    .filter(b -> b.seatId() != postMigrationBookings.get(b.id()).seatId())
                    .count();
            assertEquals(expectedAuditRows, queryInt(conn, "SELECT COUNT(*) FROM booking_seat_migration_audit"));
            assertTrue(expectedAuditRows > 0, "Seeded dataset must exercise booking seat_id remapping audit");

            // 6. Requirement 9: Apply unique constraint and foreign key cleanly after reconciliation
            executeSql(conn, "ALTER TABLE seats ADD CONSTRAINT uk_seats_event_seat_number UNIQUE (event_id, seat_number)");
            executeSql(conn, "ALTER TABLE bookings ADD CONSTRAINT fk_bookings_seat_id FOREIGN KEY (seat_id) REFERENCES seats(id) ON DELETE RESTRICT ON UPDATE RESTRICT");

            assertEquals(1, queryInt(conn,
                    "SELECT COUNT(*) FROM information_schema.table_constraints " +
                            "WHERE table_schema = DATABASE() AND table_name = 'seats' AND constraint_name = 'uk_seats_event_seat_number' AND constraint_type = 'UNIQUE'"));
            assertEquals(1, queryInt(conn,
                    "SELECT COUNT(*) FROM information_schema.table_constraints " +
                            "WHERE table_schema = DATABASE() AND table_name = 'bookings' AND constraint_name = 'fk_bookings_seat_id' AND constraint_type = 'FOREIGN KEY'"));

            // Negative constraint checks: DB now blocks duplicate seat and orphan booking writes
            SQLException dupAfterMigration = assertThrows(SQLException.class, () ->
                    executeSql(conn, "INSERT INTO seats (event_id, seat_number, status) VALUES (1, 'A1', 'AVAILABLE')"));
            assertEquals(MYSQL_ERR_DUP_ENTRY, dupAfterMigration.getErrorCode());

            SQLException orphanBooking = assertThrows(SQLException.class, () ->
                    executeSql(conn, "INSERT INTO bookings (seat_id, event_id, status) VALUES (999999, 1, 'PENDING')"));
            assertEquals(MYSQL_ERR_NO_REFERENCED_ROW_2, orphanBooking.getErrorCode());
        }

        // 7. Requirement 10: Boot the real Spring Boot application against the migrated schema with ddl-auto=validate.
        //    Pass overrides as command-line arguments (--key=value) so Spring's CommandLinePropertySource takes
        //    precedence over application-test.properties's fail-closed fallback URL and create-drop setting
        //    (SpringApplicationBuilder.properties(...) only populates lowest-precedence defaultProperties).
        try (ConfigurableApplicationContext ctx = new SpringApplicationBuilder(BackendApplication.class)
                .web(WebApplicationType.SERVLET)
                .run(
                        "--spring.profiles.active=test",
                        "--server.port=0",
                        "--spring.datasource.url=" + jdbcUrl,
                        "--spring.datasource.username=" + mysql.getUsername(),
                        "--spring.datasource.password=" + mysql.getPassword(),
                        "--spring.jpa.hibernate.ddl-auto=validate",
                        "--spring.data.redis.host=" + redis.getHost(),
                        "--spring.data.redis.port=" + redis.getMappedPort(6379),
                        "--spring.task.scheduling.enabled=false"
                )) {

            assertEquals("validate", ctx.getEnvironment().getProperty("spring.jpa.hibernate.ddl-auto"));
            assertEquals(jdbcUrl, ctx.getEnvironment().getProperty("spring.datasource.url"));
            assertEquals(redis.getHost(), ctx.getEnvironment().getProperty("spring.data.redis.host"));
            assertEquals(String.valueOf(redis.getMappedPort(6379)), ctx.getEnvironment().getProperty("spring.data.redis.port"));

            DataSource appDataSource = ctx.getBean(DataSource.class);
            try (Connection appConn = appDataSource.getConnection()) {
                assertIsolatedTestJdbcUrl(appConn.getMetaData().getURL());
            }

            EventRepository eventRepository = ctx.getBean(EventRepository.class);
            SeatRepository seatRepository = ctx.getBean(SeatRepository.class);
            BookingRepository bookingRepository = ctx.getBean(BookingRepository.class);
            SeatService seatService = ctx.getBean(SeatService.class);
            BookingService bookingService = ctx.getBean(BookingService.class);

            assertEquals(3L, eventRepository.count());
            assertEquals(13L, seatRepository.count());
            assertEquals(15L, bookingRepository.count());

            // Creating a duplicate seat through the application now fails cleanly with 409 CONFLICT
            Seat dupSeatReq = new Seat();
            dupSeatReq.setEventId(1);
            dupSeatReq.setSeatNumber("A1");
            ResponseStatusException dupSeatEx = assertThrows(ResponseStatusException.class,
                    () -> seatService.createSeat(dupSeatReq));
            assertEquals(HttpStatus.CONFLICT, dupSeatEx.getStatusCode());

            // Attempting to book canonical seat (1, 'A1') fails with 409 CONFLICT and preserves its 6 CONFIRMED bookings
            Seat canonicalE1A1 = seatRepository.findByEventIdAndSeatNumber(1, "A1").orElseThrow();
            assertEquals("BOOKED", canonicalE1A1.getStatus());

            Booking newBookingReq = new Booking();
            newBookingReq.setEventId(1);
            newBookingReq.setSeatId(canonicalE1A1.getId());
            newBookingReq.setIdempotencyKey("post-migration-check-e1-a1");
            ResponseStatusException bookConflictEx = assertThrows(ResponseStatusException.class,
                    () -> bookingService.createBooking(newBookingReq));
            assertEquals(HttpStatus.CONFLICT, bookConflictEx.getStatusCode());

            long e1a1Confirmed = bookingRepository.findAll().stream()
                    .filter(b -> Objects.equals(b.getSeatId(), canonicalE1A1.getId()) && "CONFIRMED".equals(b.getStatus()))
                    .count();
            assertEquals(6L, e1a1Confirmed);
        }
    }

    private static void assertIsolatedTestJdbcUrl(String url) {
        assertNotNull(url, "JDBC URL must not be null");
        assertTrue(url.startsWith("jdbc:mysql://"), "Expected MySQL JDBC URL, got: " + url);
        assertTrue(url.contains(":" + mysql.getFirstMappedPort() + "/"),
                "JDBC URL must target Testcontainers mapped port " + mysql.getFirstMappedPort() + ", got: " + url);
        assertFalse(url.contains("localhost:3306/seatlock"),
                "Test must NEVER connect to localhost:3306/seatlock: " + url);
        assertFalse(url.contains("/seatlock"),
                "Test must NEVER connect to /seatlock schema: " + url);
    }

    private static void createLegacySchema(Connection conn) throws SQLException {
        executeSql(conn, """
                CREATE TABLE events (
                    id INT NOT NULL AUTO_INCREMENT,
                    title VARCHAR(255),
                    language VARCHAR(255),
                    location VARCHAR(255),
                    date VARCHAR(255),
                    PRIMARY KEY (id)
                ) ENGINE=InnoDB
                """);
        executeSql(conn, """
                CREATE TABLE seats (
                    id INT NOT NULL AUTO_INCREMENT,
                    event_id INT,
                    seat_number VARCHAR(255),
                    status VARCHAR(255),
                    locked_until DATETIME(6),
                    lock_token VARCHAR(255),
                    PRIMARY KEY (id)
                ) ENGINE=InnoDB
                """);
        executeSql(conn, """
                CREATE TABLE bookings (
                    id INT NOT NULL AUTO_INCREMENT,
                    seat_id INT,
                    event_id INT,
                    status VARCHAR(255),
                    created_at DATETIME(6),
                    idempotency_key VARCHAR(255),
                    lock_token VARCHAR(255),
                    PRIMARY KEY (id),
                    CONSTRAINT uk_bookings_idempotency_key UNIQUE (idempotency_key)
                ) ENGINE=InnoDB
                """);
    }

    private static void seedLegacyDuplicateDataset(Connection conn) throws SQLException {
        executeSql(conn, "INSERT INTO events (id, title, language, location, date) VALUES " +
                "(1, 'Rock Concert', 'English', 'Arena', '2026-12-01')," +
                "(2, 'Jazz Night', 'English', 'Hall', '2026-12-02')," +
                "(3, 'Tech Summit', 'English', 'Auditorium', '2026-12-03')");

        // 13 duplicate logical seat groups totaling 36 rows:
        // Group 1 (1, A1): 6 rows -> 6 CONFIRMED bookings
        List<Integer> e1a1Seats = insertDuplicateSeats(conn, 1, "A1", List.of("BOOKED", "BOOKED", "BOOKED", "BOOKED", "BOOKED", "BOOKED"));
        // Group 2 (1, A2): 3 rows -> 3 CONFIRMED bookings
        List<Integer> e1a2Seats = insertDuplicateSeats(conn, 1, "A2", List.of("BOOKED", "BOOKED", "BOOKED"));
        // Group 3 (2, A1): 3 rows -> 2 CONFIRMED bookings + 1 unbooked AVAILABLE duplicate
        List<Integer> e2a1Seats = insertDuplicateSeats(conn, 2, "A1", List.of("BOOKED", "BOOKED", "AVAILABLE"));
        // Group 4 (1, B1): 3 rows -> 1 historical CANCELLED booking on middle duplicate seat
        List<Integer> e1b1Seats = insertDuplicateSeats(conn, 1, "B1", List.of("AVAILABLE", "AVAILABLE", "AVAILABLE"));
        // Group 5 (1, B2): 3 rows -> 1 historical EXPIRED booking on last duplicate seat
        List<Integer> e1b2Seats = insertDuplicateSeats(conn, 1, "B2", List.of("AVAILABLE", "AVAILABLE", "AVAILABLE"));
        // Group 6 (1, B3): 2 rows -> 1 active PENDING booking on 2nd duplicate seat (ensures canonical selection prefers active seat, not MIN(id))
        List<Integer> e1b3Seats = insertDuplicateSeats(conn, 1, "B3", List.of("AVAILABLE", "BOOKED"));
        // Group 7 (2, A2): 2 rows -> 1 legacy CANCELLED booking with NULL created_at, idempotency_key, lock_token
        List<Integer> e2a2Seats = insertDuplicateSeats(conn, 2, "A2", List.of("AVAILABLE", "AVAILABLE"));
        // Groups 8..13 (14 rows, 0 bookings)
        insertDuplicateSeats(conn, 2, "B1", List.of("AVAILABLE", "AVAILABLE"));
        insertDuplicateSeats(conn, 2, "B2", List.of("AVAILABLE", "AVAILABLE"));
        insertDuplicateSeats(conn, 3, "A1", List.of("AVAILABLE", "AVAILABLE", "AVAILABLE"));
        insertDuplicateSeats(conn, 3, "A2", List.of("AVAILABLE", "AVAILABLE", "AVAILABLE"));
        insertDuplicateSeats(conn, 3, "B1", List.of("AVAILABLE", "AVAILABLE"));
        insertDuplicateSeats(conn, 3, "B2", List.of("AVAILABLE", "AVAILABLE"));

        LocalDateTime baseTime = LocalDateTime.of(2026, 10, 1, 10, 0, 0);
        int idx = 0;

        // 11 CONFIRMED bookings (historical NULL idempotency_key & lock_token)
        for (Integer seatId : e1a1Seats) {
            insertBooking(conn, seatId, 1, "CONFIRMED", Timestamp.valueOf(baseTime.plusMinutes(idx++)), null, null);
        }
        for (Integer seatId : e1a2Seats) {
            insertBooking(conn, seatId, 1, "CONFIRMED", Timestamp.valueOf(baseTime.plusMinutes(idx++)), null, null);
        }
        insertBooking(conn, e2a1Seats.get(0), 2, "CONFIRMED", Timestamp.valueOf(baseTime.plusMinutes(idx++)), null, null);
        insertBooking(conn, e2a1Seats.get(1), 2, "CONFIRMED", Timestamp.valueOf(baseTime.plusMinutes(idx++)), null, null);

        // 4 non-confirmed bookings referencing duplicate groups (total = 15)
        insertBooking(conn, e1b1Seats.get(1), 1, "CANCELLED", Timestamp.valueOf(baseTime.plusMinutes(idx++)), null, null);
        insertBooking(conn, e1b2Seats.get(2), 1, "EXPIRED", Timestamp.valueOf(baseTime.plusMinutes(idx++)), null, null);
        insertBooking(conn, e1b3Seats.get(1), 1, "PENDING", Timestamp.valueOf(LocalDateTime.now().minusMinutes(2)), "idem-active-pending-1", "tok-active-pending-1");
        insertBooking(conn, e2a2Seats.get(1), 2, "CANCELLED", null, null, null);
    }

    private static List<Integer> insertDuplicateSeats(Connection conn, int eventId, String seatNumber, List<String> statuses)
            throws SQLException {
        List<Integer> ids = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO seats (event_id, seat_number, status) VALUES (?, ?, ?)",
                Statement.RETURN_GENERATED_KEYS)) {
            for (String status : statuses) {
                ps.setInt(1, eventId);
                ps.setString(2, seatNumber);
                ps.setString(3, status);
                ps.executeUpdate();
                try (ResultSet rs = ps.getGeneratedKeys()) {
                    assertTrue(rs.next());
                    ids.add(rs.getInt(1));
                }
            }
        }
        return ids;
    }

    private static void insertBooking(
            Connection conn,
            int seatId,
            int eventId,
            String status,
            Timestamp createdAt,
            String idempotencyKey,
            String lockToken) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO bookings (seat_id, event_id, status, created_at, idempotency_key, lock_token) VALUES (?, ?, ?, ?, ?, ?)")) {
            ps.setInt(1, seatId);
            ps.setInt(2, eventId);
            ps.setString(3, status);
            ps.setTimestamp(4, createdAt);
            ps.setString(5, idempotencyKey);
            ps.setString(6, lockToken);
            ps.executeUpdate();
        }
    }

    private static void runMigrationStage1SafeGroupsAndConflictQuarantine(Connection conn) throws SQLException {
        executeSql(conn, """
                CREATE TABLE IF NOT EXISTS booking_seat_migration_audit (
                    audit_id BIGINT NOT NULL AUTO_INCREMENT,
                    booking_id INT NOT NULL,
                    event_id INT NOT NULL,
                    seat_number VARCHAR(255) NOT NULL,
                    original_seat_id INT NOT NULL,
                    canonical_seat_id INT NOT NULL,
                    booking_status VARCHAR(255) NOT NULL,
                    migration_stage VARCHAR(64) NOT NULL,
                    migrated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
                    PRIMARY KEY (audit_id)
                ) ENGINE=InnoDB
                """);

        executeSql(conn, """
                CREATE TABLE IF NOT EXISTS confirmed_booking_conflicts (
                    conflict_id BIGINT NOT NULL AUTO_INCREMENT,
                    event_id INT NOT NULL,
                    seat_number VARCHAR(255) NOT NULL,
                    logical_seat_confirmed_count INT NOT NULL,
                    booking_id INT NOT NULL,
                    original_seat_id INT NOT NULL,
                    canonical_seat_id INT NULL,
                    booking_status VARCHAR(255) NOT NULL,
                    reconciliation_status VARCHAR(64) NOT NULL,
                    operator_notes VARCHAR(500),
                    detected_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
                    PRIMARY KEY (conflict_id)
                ) ENGINE=InnoDB
                """);

        boolean prevAutoCommit = conn.getAutoCommit();
        conn.setAutoCommit(false);
        try {
            // Flag every logical seat having > 1 CONFIRMED booking for explicit operator reconciliation (do NOT auto-merge)
            executeSql(conn, """
                    INSERT INTO confirmed_booking_conflicts (
                        event_id, seat_number, logical_seat_confirmed_count,
                        booking_id, original_seat_id, canonical_seat_id,
                        booking_status, reconciliation_status, operator_notes
                    )
                    SELECT
                        s.event_id,
                        s.seat_number,
                        c.confirmed_count,
                        b.id,
                        b.seat_id,
                        NULL,
                        b.status,
                        'PENDING_OPERATOR_RECONCILIATION',
                        'Multiple CONFIRMED bookings exist for same logical seat; manual operator review required'
                    FROM bookings b
                    JOIN seats s ON b.seat_id = s.id
                    JOIN (
                        SELECT s2.event_id, s2.seat_number, COUNT(*) AS confirmed_count
                        FROM bookings b2
                        JOIN seats s2 ON b2.seat_id = s2.id
                        WHERE b2.status = 'CONFIRMED'
                        GROUP BY s2.event_id, s2.seat_number
                        HAVING COUNT(*) > 1
                    ) c ON c.event_id = s.event_id AND c.seat_number = s.seat_number
                    WHERE b.status = 'CONFIRMED'
                    ORDER BY s.event_id, s.seat_number, b.id
                    """);

            // Build canonical mapping ONLY for safe duplicate groups (<= 1 active PENDING/CONFIRMED booking)
            executeSql(conn, "DROP TEMPORARY TABLE IF EXISTS tmp_safe_seat_map");
            executeSql(conn, """
                    CREATE TEMPORARY TABLE tmp_safe_seat_map AS
                    SELECT
                        s.id AS original_seat_id,
                        canon.canonical_seat_id,
                        s.event_id,
                        s.seat_number
                    FROM seats s
                    JOIN (
                        SELECT
                            s1.event_id,
                            s1.seat_number,
                            COALESCE(
                                MIN(CASE WHEN b1.status IN ('CONFIRMED', 'PENDING') THEN s1.id END),
                                MIN(CASE WHEN b1.id IS NOT NULL THEN s1.id END),
                                MIN(s1.id)
                            ) AS canonical_seat_id
                        FROM seats s1
                        LEFT JOIN bookings b1 ON b1.seat_id = s1.id
                        WHERE NOT EXISTS (
                            SELECT 1
                            FROM confirmed_booking_conflicts cbc
                            WHERE cbc.event_id = s1.event_id AND cbc.seat_number = s1.seat_number
                        )
                        GROUP BY s1.event_id, s1.seat_number
                        HAVING COUNT(DISTINCT s1.id) > 1
                    ) canon ON canon.event_id = s.event_id AND canon.seat_number = s.seat_number
                    """);

            // Record audit trail for any booking seat_id changes in safe groups
            executeSql(conn, """
                    INSERT INTO booking_seat_migration_audit (
                        booking_id, event_id, seat_number, original_seat_id, canonical_seat_id,
                        booking_status, migration_stage
                    )
                    SELECT
                        b.id, b.event_id, m.seat_number, b.seat_id, m.canonical_seat_id,
                        b.status, 'SAFE_DEDUP_PHASE_1'
                    FROM bookings b
                    JOIN tmp_safe_seat_map m ON b.seat_id = m.original_seat_id
                    WHERE b.seat_id <> m.canonical_seat_id
                    """);

            // Remap safe bookings to their canonical seat_id
            executeSql(conn, """
                    UPDATE bookings b
                    JOIN tmp_safe_seat_map m ON b.seat_id = m.original_seat_id
                    SET b.seat_id = m.canonical_seat_id
                    WHERE b.seat_id <> m.canonical_seat_id
                    """);

            // Ensure canonical safe seat status is BOOKED if it has any active booking
            executeSql(conn, """
                    UPDATE seats s
                    JOIN (SELECT DISTINCT canonical_seat_id FROM tmp_safe_seat_map) c ON s.id = c.canonical_seat_id
                    SET s.status = CASE
                        WHEN EXISTS (
                            SELECT 1 FROM bookings b
                            WHERE b.seat_id = s.id AND b.status IN ('CONFIRMED', 'PENDING')
                        ) THEN 'BOOKED'
                        ELSE s.status
                    END
                    """);

            // Verify zero bookings reference non-canonical safe seat rows before deletion
            int lingeringRefs = queryInt(conn, """
                    SELECT COUNT(*) FROM bookings b
                    JOIN tmp_safe_seat_map m ON b.seat_id = m.original_seat_id
                    WHERE m.original_seat_id <> m.canonical_seat_id
                    """);
            if (lingeringRefs != 0) {
                throw new IllegalStateException("Aborted Stage 1: bookings still reference non-canonical safe seats: " + lingeringRefs);
            }

            // Delete only unreferenced redundant duplicates in safe groups
            executeSql(conn, """
                    DELETE s FROM seats s
                    JOIN tmp_safe_seat_map m ON s.id = m.original_seat_id
                    WHERE m.original_seat_id <> m.canonical_seat_id
                    """);

            executeSql(conn, "DROP TEMPORARY TABLE IF EXISTS tmp_safe_seat_map");
            conn.commit();
        } catch (Exception ex) {
            conn.rollback();
            throw ex;
        } finally {
            conn.setAutoCommit(prevAutoCommit);
        }
    }

    private static void runMigrationStage2OperatorApprovedSeatConsolidation(Connection conn) throws SQLException {
        boolean prevAutoCommit = conn.getAutoCommit();
        conn.setAutoCommit(false);
        try {
            // Consolidate physical seat rows for the operator-approved conflict groups ONLY after review,
            // preserving all CONFIRMED bookings and leaving them flagged for customer reconciliation.
            executeSql(conn, "DROP TEMPORARY TABLE IF EXISTS tmp_conflict_seat_map");
            executeSql(conn, """
                    CREATE TEMPORARY TABLE tmp_conflict_seat_map AS
                    SELECT
                        s.id AS original_seat_id,
                        canon.canonical_seat_id,
                        s.event_id,
                        s.seat_number
                    FROM seats s
                    JOIN (
                        SELECT
                            s1.event_id,
                            s1.seat_number,
                            MIN(s1.id) AS canonical_seat_id
                        FROM seats s1
                        WHERE EXISTS (
                            SELECT 1
                            FROM confirmed_booking_conflicts cbc
                            WHERE cbc.event_id = s1.event_id AND cbc.seat_number = s1.seat_number
                        )
                        GROUP BY s1.event_id, s1.seat_number
                        HAVING COUNT(*) > 1
                    ) canon ON canon.event_id = s.event_id AND canon.seat_number = s.seat_number
                    """);

            executeSql(conn, """
                    INSERT INTO booking_seat_migration_audit (
                        booking_id, event_id, seat_number, original_seat_id, canonical_seat_id,
                        booking_status, migration_stage
                    )
                    SELECT
                        b.id, b.event_id, m.seat_number, b.seat_id, m.canonical_seat_id,
                        b.status, 'OPERATOR_SIGNED_CONFLICT_CONSOLIDATION'
                    FROM bookings b
                    JOIN tmp_conflict_seat_map m ON b.seat_id = m.original_seat_id
                    WHERE b.seat_id <> m.canonical_seat_id
                    """);

            executeSql(conn, """
                    UPDATE bookings b
                    JOIN tmp_conflict_seat_map m ON b.seat_id = m.original_seat_id
                    SET b.seat_id = m.canonical_seat_id
                    WHERE b.seat_id <> m.canonical_seat_id
                    """);

            executeSql(conn, """
                    UPDATE seats s
                    JOIN (SELECT DISTINCT canonical_seat_id FROM tmp_conflict_seat_map) c ON s.id = c.canonical_seat_id
                    SET s.status = 'BOOKED'
                    """);

            // Keep conflicts explicitly open as NOT resolved — only seat rows are consolidated
            executeSql(conn, """
                    UPDATE confirmed_booking_conflicts cbc
                    JOIN (
                        SELECT DISTINCT event_id, seat_number, canonical_seat_id
                        FROM tmp_conflict_seat_map
                    ) m ON cbc.event_id = m.event_id AND cbc.seat_number = m.seat_number
                    SET cbc.canonical_seat_id = m.canonical_seat_id,
                        cbc.reconciliation_status = 'CONSOLIDATED_REQUIRES_CUSTOMER_RESOLUTION',
                        cbc.operator_notes = 'Physical seat consolidated with operator sign-off; multi-CONFIRMED customer reconciliation still open'
                    """);

            int lingeringRefs = queryInt(conn, """
                    SELECT COUNT(*) FROM bookings b
                    JOIN tmp_conflict_seat_map m ON b.seat_id = m.original_seat_id
                    WHERE m.original_seat_id <> m.canonical_seat_id
                    """);
            if (lingeringRefs != 0) {
                throw new IllegalStateException("Aborted Stage 2: bookings still reference non-canonical conflict seats: " + lingeringRefs);
            }

            executeSql(conn, """
                    DELETE s FROM seats s
                    JOIN tmp_conflict_seat_map m ON s.id = m.original_seat_id
                    WHERE m.original_seat_id <> m.canonical_seat_id
                    """);

            executeSql(conn, "DROP TEMPORARY TABLE IF EXISTS tmp_conflict_seat_map");
            conn.commit();
        } catch (Exception ex) {
            conn.rollback();
            throw ex;
        } finally {
            conn.setAutoCommit(prevAutoCommit);
        }
    }

    private static Map<Integer, BookingSnapshot> captureBookingSnapshots(Connection conn) throws SQLException {
        Map<Integer, BookingSnapshot> map = new LinkedHashMap<>();
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery(
                     "SELECT id, seat_id, event_id, status, created_at, idempotency_key, lock_token FROM bookings ORDER BY id")) {
            while (rs.next()) {
                BookingSnapshot snap = new BookingSnapshot(
                        rs.getInt("id"),
                        rs.getInt("seat_id"),
                        rs.getInt("event_id"),
                        rs.getString("status"),
                        rs.getTimestamp("created_at"),
                        rs.getString("idempotency_key"),
                        rs.getString("lock_token")
                );
                map.put(snap.id(), snap);
            }
        }
        return map;
    }

    private static void executeSql(Connection conn, String sql) throws SQLException {
        try (Statement st = conn.createStatement()) {
            st.execute(sql);
        }
    }

    private static int queryInt(Connection conn, String sql) throws SQLException {
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery(sql)) {
            assertTrue(rs.next(), "Expected single-row integer result for: " + sql);
            return rs.getInt(1);
        }
    }
}
