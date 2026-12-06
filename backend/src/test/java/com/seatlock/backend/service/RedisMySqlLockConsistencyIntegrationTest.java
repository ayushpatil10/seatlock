package com.seatlock.backend.service;

import com.seatlock.backend.model.Booking;
import com.seatlock.backend.model.Event;
import com.seatlock.backend.model.Seat;
import com.seatlock.backend.repository.BookingRepository;
import com.seatlock.backend.repository.EventRepository;
import com.seatlock.backend.repository.SeatRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.web.server.ResponseStatusException;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;
import org.testcontainers.utility.DockerImageName;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.reset;

@SpringBootTest
@ActiveProfiles("test")
@Testcontainers
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class RedisMySqlLockConsistencyIntegrationTest {

    @Container
    @ServiceConnection
    static final MySQLContainer mysql = new MySQLContainer(DockerImageName.parse("mysql:8.0.45"));

    @Container
    static final GenericContainer<?> redis = new GenericContainer<>(DockerImageName.parse("redis:7.4-alpine"))
            .withExposedPorts(6379);

    @DynamicPropertySource
    static void registerRedisProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.data.redis.host", redis::getHost);
        registry.add("spring.data.redis.port", () -> redis.getMappedPort(6379));
    }

    @Autowired
    private DataSource dataSource;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private BookingService bookingService;

    @Autowired
    private SeatService seatService;

    @MockitoSpyBean
    private SeatLockService seatLockService;

    @Autowired
    private RedisTemplate<String, String> redisTemplate;

    @MockitoSpyBean
    private BookingRepository bookingRepository;

    @MockitoSpyBean
    private SeatRepository seatRepository;

    @Autowired
    private EventRepository eventRepository;

    @BeforeEach
    void setUp() throws Exception {
        try (Connection conn = dataSource.getConnection()) {
            String url = conn.getMetaData().getURL();
            assertFalse(url.contains("localhost:3306/seatlock"));
            assertFalse(url.contains("/seatlock"));
        }
        cleanState();
    }

    @AfterEach
    void tearDown() {
        reset(bookingRepository, seatRepository, seatLockService);
        cleanState();
    }

    private void cleanState() {
        bookingRepository.deleteAll();
        seatRepository.deleteAll();
        eventRepository.deleteAll();
        var keys = redisTemplate.keys("seat:lock:*");
        if (keys != null && !keys.isEmpty()) {
            redisTemplate.delete(keys);
        }
    }

    @Test
    void createBooking_commitRetainsRedisLock_and_rollbackReleasesRedisLock() {
        Event event = eventRepository.saveAndFlush(
                new Event(null, "Redis Consistency Concert", "English", "Arena", "2026-12-31"));
        Seat seat1 = seatRepository.saveAndFlush(new Seat(null, event.getId(), "A1", "AVAILABLE"));
        Seat seat2 = seatRepository.saveAndFlush(new Seat(null, event.getId(), "A2", "AVAILABLE"));

        // 1. Successful createBooking commits -> Redis lock retained with unique token and positive TTL
        Booking req1 = new Booking();
        req1.setEventId(event.getId());
        req1.setSeatId(seat1.getId());
        req1.setIdempotencyKey("redis-commit-key");

        Booking created = bookingService.createBooking(req1);
        assertNotNull(created.getId());

        String key1 = SeatLockService.lockKey(seat1.getId());
        assertTrue(Boolean.TRUE.equals(redisTemplate.hasKey(key1)), "Redis lock must remain after commit");
        String storedToken = redisTemplate.opsForValue().get(key1);
        assertNotNull(storedToken);
        assertNotEquals("LOCKED", storedToken);
        Long ttlSeconds = redisTemplate.getExpire(key1, TimeUnit.SECONDS);
        assertNotNull(ttlSeconds);
        assertTrue(ttlSeconds > 0);

        // 2. Rollback via duplicate idempotencyKey on different seat -> Redis lock on seat2 must be released
        Booking failingReq = new Booking();
        failingReq.setEventId(event.getId());
        failingReq.setSeatId(seat2.getId());
        failingReq.setIdempotencyKey("redis-commit-key");

        ResponseStatusException ex = assertThrows(ResponseStatusException.class,
                () -> bookingService.createBooking(failingReq));
        assertEquals(HttpStatus.CONFLICT, ex.getStatusCode());

        String key2 = SeatLockService.lockKey(seat2.getId());
        assertFalse(Boolean.TRUE.equals(redisTemplate.hasKey(key2)),
                "Redis lock acquired during failed createBooking must be released on rollback");
        assertEquals("AVAILABLE", seatRepository.findById(seat2.getId()).orElseThrow().getStatus());
        // Original seat1 lock must remain untouched
        assertTrue(Boolean.TRUE.equals(redisTemplate.hasKey(key1)));
    }

    @Test
    void cancelBooking_commitReleasesRedisLock_and_rollbackRetainsRedisLock() {
        Event event = eventRepository.saveAndFlush(
                new Event(null, "Cancel Redis Test", "English", "Arena", "2026-12-31"));
        Seat seat = seatRepository.saveAndFlush(new Seat(null, event.getId(), "B1", "AVAILABLE"));

        Booking req = new Booking();
        req.setEventId(event.getId());
        req.setSeatId(seat.getId());
        req.setIdempotencyKey("cancel-redis-key");
        Booking created = bookingService.createBooking(req);

        String lockKey = SeatLockService.lockKey(seat.getId());
        assertTrue(Boolean.TRUE.equals(redisTemplate.hasKey(lockKey)));

        // 1. Force DB rollback inside cancelBooking -> Redis lock MUST be retained
        doThrow(new RuntimeException("Simulated DB write failure during cancel"))
                .when(bookingRepository).save(any(Booking.class));

        assertThrows(RuntimeException.class, () -> bookingService.cancelBooking(created.getId()));
        assertTrue(Boolean.TRUE.equals(redisTemplate.hasKey(lockKey)),
                "Redis lock must NOT be released when cancelBooking rolls back");
        assertEquals("PENDING", bookingRepository.findById(created.getId()).orElseThrow().getStatus());
        assertEquals("BOOKED", seatRepository.findById(seat.getId()).orElseThrow().getStatus());

        // 2. Allow DB commit -> Redis lock MUST be released after commit
        reset(bookingRepository);
        Booking cancelled = bookingService.cancelBooking(created.getId());
        assertEquals("CANCELLED", cancelled.getStatus());
        assertFalse(Boolean.TRUE.equals(redisTemplate.hasKey(lockKey)),
                "Redis lock must be released after cancelBooking commits");
        assertEquals("AVAILABLE", seatRepository.findById(seat.getId()).orElseThrow().getStatus());
    }

    @Test
    void expireBooking_commitReleasesRedisLock_and_rollbackRetainsRedisLock() {
        Event event = eventRepository.saveAndFlush(
                new Event(null, "Expire Redis Test", "English", "Arena", "2026-12-31"));
        Seat seat = seatRepository.saveAndFlush(new Seat(null, event.getId(), "C1", "AVAILABLE"));

        Booking req = new Booking();
        req.setEventId(event.getId());
        req.setSeatId(seat.getId());
        req.setIdempotencyKey("expire-redis-key");
        Booking created = bookingService.createBooking(req);

        // Age the PENDING booking beyond 10 minutes directly in test DB
        jdbcTemplate.update(
                "UPDATE bookings SET created_at = ? WHERE id = ?",
                Timestamp.valueOf(LocalDateTime.now().minusMinutes(15)),
                created.getId());

        String lockKey = SeatLockService.lockKey(seat.getId());
        assertTrue(Boolean.TRUE.equals(redisTemplate.hasKey(lockKey)));

        // 1. Force DB rollback inside expireBooking -> Redis lock MUST be retained
        doThrow(new RuntimeException("Simulated DB write failure during expire"))
                .when(bookingRepository).save(any(Booking.class));

        assertThrows(RuntimeException.class, () -> bookingService.expireBooking(created.getId()));
        assertTrue(Boolean.TRUE.equals(redisTemplate.hasKey(lockKey)),
                "Redis lock must NOT be released when expireBooking rolls back");
        assertEquals("PENDING", bookingRepository.findById(created.getId()).orElseThrow().getStatus());

        // 2. Allow DB commit -> Redis lock MUST be released after commit
        reset(bookingRepository);
        Booking expired = bookingService.expireBooking(created.getId());
        assertEquals("EXPIRED", expired.getStatus());
        assertFalse(Boolean.TRUE.equals(redisTemplate.hasKey(lockKey)),
                "Redis lock must be released after expireBooking commits");
        assertEquals("AVAILABLE", seatRepository.findById(seat.getId()).orElseThrow().getStatus());
    }

    @Test
    void seatServiceLockSeat_commitRetainsLock_and_rollbackReleasesLock() {
        Event event = eventRepository.saveAndFlush(
                new Event(null, "SeatLock Test", "English", "Arena", "2026-12-31"));
        Seat seat1 = seatRepository.saveAndFlush(new Seat(null, event.getId(), "D1", "AVAILABLE"));
        Seat seat2 = seatRepository.saveAndFlush(new Seat(null, event.getId(), "D2", "AVAILABLE"));

        // 1. Rollback during SeatService.lockSeat -> Redis lock released
        doThrow(new RuntimeException("Simulated DB saveAndFlush failure"))
                .when(seatRepository).saveAndFlush(any(Seat.class));

        assertThrows(RuntimeException.class, () -> seatService.lockSeat(seat1.getId()));
        String key1 = SeatLockService.lockKey(seat1.getId());
        assertFalse(Boolean.TRUE.equals(redisTemplate.hasKey(key1)),
                "Redis lock must be released when SeatService.lockSeat rolls back");
        assertEquals("AVAILABLE", seatRepository.findById(seat1.getId()).orElseThrow().getStatus());

        // 2. Commit during SeatService.lockSeat -> Redis lock retained
        reset(seatRepository);
        Seat locked = seatService.lockSeat(seat2.getId());
        assertEquals("LOCKED", locked.getStatus());
        String key2 = SeatLockService.lockKey(seat2.getId());
        assertTrue(Boolean.TRUE.equals(redisTemplate.hasKey(key2)),
                "Redis lock must be retained when SeatService.lockSeat commits");
    }

    @Test
    void seatLockService_staleOwnerCannotDeleteNewOwnersLockAfterTtlExpiry() throws Exception {
        int seatId = 9999;
        String lockKey = SeatLockService.lockKey(seatId);

        // Owner A acquires lock
        String ownerAToken = seatLockService.acquireLock(seatId);
        assertNotNull(ownerAToken);
        assertEquals(ownerAToken, redisTemplate.opsForValue().get(lockKey));

        // Simulate TTL expiry in real Redis
        assertTrue(Boolean.TRUE.equals(redisTemplate.expire(lockKey, Duration.ofMillis(50))));
        Thread.sleep(150);
        assertFalse(Boolean.TRUE.equals(redisTemplate.hasKey(lockKey)));

        // Owner B acquires new lock after expiry
        String ownerBToken = seatLockService.acquireLock(seatId);
        assertNotNull(ownerBToken);
        assertNotEquals(ownerAToken, ownerBToken);

        // Stale Owner A tries to release -> atomic Lua check MUST reject and preserve Owner B's lock
        assertFalse(seatLockService.releaseLock(seatId, ownerAToken),
                "Stale owner token must not release another owner's lock");
        assertEquals(ownerBToken, redisTemplate.opsForValue().get(lockKey),
                "Owner B's Redis lock value must remain intact");

        // Owner B can release its own lock cleanly
        assertTrue(seatLockService.releaseLock(seatId, ownerBToken));
        assertFalse(Boolean.TRUE.equals(redisTemplate.hasKey(lockKey)));
    }

    @Test
    void cancelBooking_immediateRebookingBeforeAfterCommitDeletesOldLock_succeedsWithoutTransient409() throws Exception {
        Event event = eventRepository.saveAndFlush(
                new Event(null, "Immediate Rebook Cancel", "English", "Arena", "2026-12-31"));
        Seat seat = seatRepository.saveAndFlush(new Seat(null, event.getId(), "E1", "AVAILABLE"));

        Booking req1 = new Booking();
        req1.setEventId(event.getId());
        req1.setSeatId(seat.getId());
        req1.setIdempotencyKey("rebook-cancel-1");
        Booking booking1 = bookingService.createBooking(req1);

        String lockKey = SeatLockService.lockKey(seat.getId());
        String token1 = redisTemplate.opsForValue().get(lockKey);
        assertNotNull(token1);
        assertEquals(token1, jdbcTemplate.queryForObject(
                "SELECT lock_token FROM bookings WHERE id = ?", String.class, booking1.getId()));

        CountDownLatch afterCommitEntered = new CountDownLatch(1);
        CountDownLatch allowOldRelease = new CountDownLatch(1);
        doAnswer(invocation -> {
            afterCommitEntered.countDown();
            assertTrue(allowOldRelease.await(10, TimeUnit.SECONDS));
            return invocation.callRealMethod();
        }).when(seatLockService).releaseLock(seat.getId(), token1);

        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<Booking> cancelFuture = executor.submit(() -> bookingService.cancelBooking(booking1.getId()));
            assertTrue(afterCommitEntered.await(10, TimeUnit.SECONDS),
                    "cancelBooking must commit MySQL and enter afterCommit before releasing token1");

            // Old Redis lock token1 is still present because afterCommit is blocked before releaseLock!
            assertEquals(token1, redisTemplate.opsForValue().get(lockKey));

            // Immediate rebooking while token1 is still in Redis must succeed cleanly with zero 409
            Booking req2 = new Booking();
            req2.setEventId(event.getId());
            req2.setSeatId(seat.getId());
            req2.setIdempotencyKey("rebook-cancel-2");
            Booking booking2 = bookingService.createBooking(req2);

            String token2 = redisTemplate.opsForValue().get(lockKey);
            assertNotNull(token2);
            assertNotEquals(token1, token2);
            assertEquals("PENDING", booking2.getStatus());

            // Let delayed afterCommit cleanup finish
            allowOldRelease.countDown();
            Booking cancelled = cancelFuture.get(10, TimeUnit.SECONDS);
            assertEquals("CANCELLED", cancelled.getStatus());

            // Delayed cleanup MUST NOT delete booking2's token2
            assertEquals(token2, redisTemplate.opsForValue().get(lockKey));
            assertEquals("BOOKED", seatRepository.findById(seat.getId()).orElseThrow().getStatus());
        } finally {
            allowOldRelease.countDown();
            executor.shutdownNow();
            executor.awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void expireBooking_immediateRebookingBeforeAfterCommitDeletesOldLock_succeedsWithoutTransient409() throws Exception {
        Event event = eventRepository.saveAndFlush(
                new Event(null, "Immediate Rebook Expire", "English", "Arena", "2026-12-31"));
        Seat seat = seatRepository.saveAndFlush(new Seat(null, event.getId(), "F1", "AVAILABLE"));

        Booking req1 = new Booking();
        req1.setEventId(event.getId());
        req1.setSeatId(seat.getId());
        req1.setIdempotencyKey("rebook-expire-1");
        Booking booking1 = bookingService.createBooking(req1);

        jdbcTemplate.update(
                "UPDATE bookings SET created_at = ? WHERE id = ?",
                Timestamp.valueOf(LocalDateTime.now().minusMinutes(15)),
                booking1.getId());

        String lockKey = SeatLockService.lockKey(seat.getId());
        String token1 = redisTemplate.opsForValue().get(lockKey);
        assertNotNull(token1);

        CountDownLatch afterCommitEntered = new CountDownLatch(1);
        CountDownLatch allowOldRelease = new CountDownLatch(1);
        doAnswer(invocation -> {
            afterCommitEntered.countDown();
            assertTrue(allowOldRelease.await(10, TimeUnit.SECONDS));
            return invocation.callRealMethod();
        }).when(seatLockService).releaseLock(seat.getId(), token1);

        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<Booking> expireFuture = executor.submit(() -> bookingService.expireBooking(booking1.getId()));
            assertTrue(afterCommitEntered.await(10, TimeUnit.SECONDS));
            assertEquals(token1, redisTemplate.opsForValue().get(lockKey));

            Booking req2 = new Booking();
            req2.setEventId(event.getId());
            req2.setSeatId(seat.getId());
            req2.setIdempotencyKey("rebook-expire-2");
            Booking booking2 = bookingService.createBooking(req2);

            String token2 = redisTemplate.opsForValue().get(lockKey);
            assertNotNull(token2);
            assertNotEquals(token1, token2);

            allowOldRelease.countDown();
            Booking expired = expireFuture.get(10, TimeUnit.SECONDS);
            assertEquals("EXPIRED", expired.getStatus());

            assertEquals(token2, redisTemplate.opsForValue().get(lockKey));
            assertEquals("BOOKED", seatRepository.findById(seat.getId()).orElseThrow().getStatus());
        } finally {
            allowOldRelease.countDown();
            executor.shutdownNow();
            executor.awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void cancelBooking_cannotDeleteNewerOwnersRedisLock() {
        Event event = eventRepository.saveAndFlush(
                new Event(null, "Newer Owner Safe", "English", "Arena", "2026-12-31"));
        Seat seat = seatRepository.saveAndFlush(new Seat(null, event.getId(), "G1", "AVAILABLE"));

        Booking req = new Booking();
        req.setEventId(event.getId());
        req.setSeatId(seat.getId());
        req.setIdempotencyKey("old-owner-key");
        Booking oldBooking = bookingService.createBooking(req);

        String lockKey = SeatLockService.lockKey(seat.getId());
        String oldToken = redisTemplate.opsForValue().get(lockKey);
        assertNotNull(oldToken);

        // Simulate Redis lock expiring/moving to a newer owner before oldBooking is cancelled
        String newerOwnerToken = "newer-owner-uuid-token";
        redisTemplate.opsForValue().set(lockKey, newerOwnerToken, Duration.ofMinutes(10));

        Booking cancelled = bookingService.cancelBooking(oldBooking.getId());
        assertEquals("CANCELLED", cancelled.getStatus());

        assertEquals(newerOwnerToken, redisTemplate.opsForValue().get(lockKey),
                "Cancelling oldBooking must never delete a newer owner's Redis lock");
    }

    @Test
    void concurrentSeatLockAndCreateBooking_serializesViaMySqlLockAndMatchesRedisOwner() throws Exception {
        Event event = eventRepository.saveAndFlush(
                new Event(null, "Concurrent SeatVsBooking", "English", "Arena", "2026-12-31"));
        Seat seat = seatRepository.saveAndFlush(new Seat(null, event.getId(), "H1", "AVAILABLE"));

        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<String> seatLockFuture = executor.submit(() -> {
                ready.countDown();
                assertTrue(start.await(5, TimeUnit.SECONDS));
                try {
                    Seat locked = seatService.lockSeat(seat.getId());
                    return "LOCKED:" + locked.getLockToken();
                } catch (ResponseStatusException ex) {
                    assertEquals(HttpStatus.CONFLICT, ex.getStatusCode());
                    return "CONFLICT";
                }
            });

            Future<String> bookingFuture = executor.submit(() -> {
                ready.countDown();
                assertTrue(start.await(5, TimeUnit.SECONDS));
                Booking req = new Booking();
                req.setEventId(event.getId());
                req.setSeatId(seat.getId());
                req.setIdempotencyKey("concurrent-seat-vs-booking");
                try {
                    Booking created = bookingService.createBooking(req);
                    return "BOOKED:" + created.getLockToken();
                } catch (ResponseStatusException ex) {
                    assertEquals(HttpStatus.CONFLICT, ex.getStatusCode());
                    return "CONFLICT";
                }
            });

            assertTrue(ready.await(5, TimeUnit.SECONDS));
            start.countDown();

            String seatOutcome = seatLockFuture.get(15, TimeUnit.SECONDS);
            String bookOutcome = bookingFuture.get(15, TimeUnit.SECONDS);

            assertEquals(1, List.of(seatOutcome, bookOutcome).stream().filter(s -> !"CONFLICT".equals(s)).count(),
                    "Exactly one concurrent operation must win the seat");

            String lockKey = SeatLockService.lockKey(seat.getId());
            String redisToken = redisTemplate.opsForValue().get(lockKey);
            assertNotNull(redisToken);

            Seat persistedSeat = seatRepository.findById(seat.getId()).orElseThrow();
            if (seatOutcome.startsWith("LOCKED:")) {
                assertEquals("LOCKED", persistedSeat.getStatus());
                assertEquals(seatOutcome.substring("LOCKED:".length()), redisToken);
            } else {
                assertEquals("BOOKED", persistedSeat.getStatus());
                assertEquals(bookOutcome.substring("BOOKED:".length()), redisToken);
            }
        } finally {
            executor.shutdownNow();
            executor.awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void concurrentCancelAndNewBooking_maintainsMySqlAndRedisConsistency() throws Exception {
        Event event = eventRepository.saveAndFlush(
                new Event(null, "Concurrent CancelVsBook", "English", "Arena", "2026-12-31"));
        Seat seat = seatRepository.saveAndFlush(new Seat(null, event.getId(), "J1", "AVAILABLE"));

        Booking req1 = new Booking();
        req1.setEventId(event.getId());
        req1.setSeatId(seat.getId());
        req1.setIdempotencyKey("concurrent-cancel-book-1");
        Booking booking1 = bookingService.createBooking(req1);

        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<Booking> cancelFuture = executor.submit(() -> {
                ready.countDown();
                assertTrue(start.await(5, TimeUnit.SECONDS));
                return bookingService.cancelBooking(booking1.getId());
            });

            Future<Booking> rebookFuture = executor.submit(() -> {
                ready.countDown();
                assertTrue(start.await(5, TimeUnit.SECONDS));
                Booking req2 = new Booking();
                req2.setEventId(event.getId());
                req2.setSeatId(seat.getId());
                req2.setIdempotencyKey("concurrent-cancel-book-2");
                try {
                    return bookingService.createBooking(req2);
                } catch (ResponseStatusException ex) {
                    assertEquals(HttpStatus.CONFLICT, ex.getStatusCode());
                    return null;
                }
            });

            assertTrue(ready.await(5, TimeUnit.SECONDS));
            start.countDown();

            Booking cancelled = cancelFuture.get(15, TimeUnit.SECONDS);
            Booking rebooked = rebookFuture.get(15, TimeUnit.SECONDS);
            assertEquals("CANCELLED", cancelled.getStatus());

            String lockKey = SeatLockService.lockKey(seat.getId());
            Seat persistedSeat = seatRepository.findById(seat.getId()).orElseThrow();
            if (rebooked != null) {
                assertEquals("PENDING", rebooked.getStatus());
                assertEquals("BOOKED", persistedSeat.getStatus());
                assertEquals(rebooked.getLockToken(), redisTemplate.opsForValue().get(lockKey));
            } else {
                assertEquals("AVAILABLE", persistedSeat.getStatus());
                assertFalse(Boolean.TRUE.equals(redisTemplate.hasKey(lockKey)));
            }
        } finally {
            executor.shutdownNow();
            executor.awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void legacyNullLockToken_cancelAndExpire_neverUnconditionallyDeleteRedisLock() {
        Event event = eventRepository.saveAndFlush(
                new Event(null, "Legacy Null Token", "English", "Arena", "2026-12-31"));
        Seat seatCancel = seatRepository.saveAndFlush(new Seat(null, event.getId(), "K1", "AVAILABLE"));
        Seat seatExpire = seatRepository.saveAndFlush(new Seat(null, event.getId(), "K2", "AVAILABLE"));

        Booking cancelReq = new Booking();
        cancelReq.setEventId(event.getId());
        cancelReq.setSeatId(seatCancel.getId());
        cancelReq.setIdempotencyKey("legacy-cancel");
        Booking legacyCancel = bookingService.createBooking(cancelReq);

        Booking expireReq = new Booking();
        expireReq.setEventId(event.getId());
        expireReq.setSeatId(seatExpire.getId());
        expireReq.setIdempotencyKey("legacy-expire");
        Booking legacyExpire = bookingService.createBooking(expireReq);

        // Simulate pre-migration rows with NULL lock_token and age expiry row beyond 10 minutes
        jdbcTemplate.update("UPDATE bookings SET lock_token = NULL WHERE id IN (?, ?)",
                legacyCancel.getId(), legacyExpire.getId());
        jdbcTemplate.update("UPDATE bookings SET created_at = ? WHERE id = ?",
                Timestamp.valueOf(LocalDateTime.now().minusMinutes(15)),
                legacyExpire.getId());

        // Simulate newer owner keys in Redis for both seats
        String cancelKey = SeatLockService.lockKey(seatCancel.getId());
        String expireKey = SeatLockService.lockKey(seatExpire.getId());
        redisTemplate.opsForValue().set(cancelKey, "newer-lock-cancel", Duration.ofMinutes(10));
        redisTemplate.opsForValue().set(expireKey, "newer-lock-expire", Duration.ofMinutes(10));

        Booking cancelled = bookingService.cancelBooking(legacyCancel.getId());
        Booking expired = bookingService.expireBooking(legacyExpire.getId());

        assertEquals("CANCELLED", cancelled.getStatus());
        assertEquals("EXPIRED", expired.getStatus());
        assertEquals("AVAILABLE", seatRepository.findById(seatCancel.getId()).orElseThrow().getStatus());
        assertEquals("AVAILABLE", seatRepository.findById(seatExpire.getId()).orElseThrow().getStatus());

        assertEquals("newer-lock-cancel", redisTemplate.opsForValue().get(cancelKey),
                "Cancelling a legacy NULL-token booking must never unconditionally delete Redis locks");
        assertEquals("newer-lock-expire", redisTemplate.opsForValue().get(expireKey),
                "Expiring a legacy NULL-token booking must never unconditionally delete Redis locks");
    }

    @Test
    void confirmBooking_mismatchedSeatEvent_throws400AndPreservesBookingSeatAndRedisLock() {
        Event event1 = eventRepository.saveAndFlush(
                new Event(null, "Event 1", "English", "Hall A", "2026-12-31"));
        Event event2 = eventRepository.saveAndFlush(
                new Event(null, "Event 2", "English", "Hall B", "2026-12-31"));
        Seat seatInEvent1 = seatRepository.saveAndFlush(new Seat(null, event1.getId(), "M1", "AVAILABLE"));

        Booking req = new Booking();
        req.setEventId(event1.getId());
        req.setSeatId(seatInEvent1.getId());
        req.setIdempotencyKey("confirm-mismatch-integration");
        Booking created = bookingService.createBooking(req);

        // Inject an inconsistent booking.event_id pointing at event2 while seat belongs to event1
        jdbcTemplate.update("UPDATE bookings SET event_id = ? WHERE id = ?",
                event2.getId(), created.getId());

        String lockKey = SeatLockService.lockKey(seatInEvent1.getId());
        String expectedToken = redisTemplate.opsForValue().get(lockKey);
        assertNotNull(expectedToken);

        ResponseStatusException ex = assertThrows(ResponseStatusException.class,
                () -> bookingService.confirmBooking(created.getId()));

        assertEquals(HttpStatus.BAD_REQUEST, ex.getStatusCode());
        assertTrue(ex.getReason().contains("Seat does not belong to this event"));
        assertEquals("PENDING", bookingRepository.findById(created.getId()).orElseThrow().getStatus());
        assertEquals("BOOKED", seatRepository.findById(seatInEvent1.getId()).orElseThrow().getStatus());
        assertEquals(expectedToken, redisTemplate.opsForValue().get(lockKey));
    }

    @Test
    void expireBooking_mismatchedSeatEvent_throws400AndPreservesBookingSeatAndRedisLock() {
        Event event1 = eventRepository.saveAndFlush(
                new Event(null, "Expire Event 1", "English", "Hall A", "2026-12-31"));
        Event event2 = eventRepository.saveAndFlush(
                new Event(null, "Expire Event 2", "English", "Hall B", "2026-12-31"));
        Seat seatInEvent1 = seatRepository.saveAndFlush(new Seat(null, event1.getId(), "M2", "AVAILABLE"));

        Booking req = new Booking();
        req.setEventId(event1.getId());
        req.setSeatId(seatInEvent1.getId());
        req.setIdempotencyKey("expire-mismatch-integration");
        Booking created = bookingService.createBooking(req);

        jdbcTemplate.update(
                "UPDATE bookings SET event_id = ?, created_at = ? WHERE id = ?",
                event2.getId(),
                Timestamp.valueOf(LocalDateTime.now().minusMinutes(15)),
                created.getId());

        String lockKey = SeatLockService.lockKey(seatInEvent1.getId());
        String expectedToken = redisTemplate.opsForValue().get(lockKey);
        assertNotNull(expectedToken);

        ResponseStatusException ex = assertThrows(ResponseStatusException.class,
                () -> bookingService.expireBooking(created.getId()));

        assertEquals(HttpStatus.BAD_REQUEST, ex.getStatusCode());
        assertTrue(ex.getReason().contains("Seat does not belong to this event"));
        assertEquals("PENDING", bookingRepository.findById(created.getId()).orElseThrow().getStatus());
        assertEquals("BOOKED", seatRepository.findById(seatInEvent1.getId()).orElseThrow().getStatus());
        assertEquals(expectedToken, redisTemplate.opsForValue().get(lockKey));
    }
}
