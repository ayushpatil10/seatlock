package com.seatlock.backend.service;

import com.seatlock.backend.AbstractMySqlIntegrationTest;
import com.seatlock.backend.model.Booking;
import com.seatlock.backend.model.Event;
import com.seatlock.backend.model.Seat;
import com.seatlock.backend.repository.BookingRepository;
import com.seatlock.backend.repository.EventRepository;
import com.seatlock.backend.repository.SeatRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.*;

class BookingIdempotencyConcurrencyIntegrationTest extends AbstractMySqlIntegrationTest {

    private static final Logger log = LoggerFactory.getLogger(BookingIdempotencyConcurrencyIntegrationTest.class);

    @Autowired
    private BookingService bookingService;

    @Autowired
    private BookingRepository bookingRepository;

    @Autowired
    private SeatRepository seatRepository;

    @Autowired
    private EventRepository eventRepository;

    @MockitoBean
    private SeatLockService seatLockService;

    @BeforeEach
    void setUp() {
        bookingRepository.deleteAll();
        seatRepository.deleteAll();
        eventRepository.deleteAll();
        reset(seatLockService);
        when(seatLockService.acquireLock(anyInt())).thenReturn("test-lock-token");
        log.info("Running idempotency concurrency test against isolated Testcontainers JDBC URL: {}", actualJdbcUrl);
    }

    @AfterEach
    void tearDown() {
        bookingRepository.deleteAll();
        seatRepository.deleteAll();
        eventRepository.deleteAll();
    }

    @Test
    void createBooking_twoConcurrentRequestsSameIdempotencyKey_bothReturnSameBookingIdSingleRowCreated()
            throws Exception {
        Event event = eventRepository.saveAndFlush(
                new Event(null, "Idempotency Concurrency Concert", "English", "Main Hall", "2026-12-31"));
        Seat seat = seatRepository.saveAndFlush(
                new Seat(null, event.getId(), "A1", "AVAILABLE"));

        final String sharedIdempotencyKey = "concurrent-idem-key-1";
        final Integer eventId = event.getId();
        final Integer seatId = seat.getId();

        ExecutorService executor = Executors.newFixedThreadPool(2);
        CountDownLatch readyLatch = new CountDownLatch(2);
        CountDownLatch startLatch = new CountDownLatch(1);
        CountDownLatch doneLatch = new CountDownLatch(2);

        List<Booking> returnedBookings = new CopyOnWriteArrayList<>();
        List<Throwable> unexpectedErrors = new CopyOnWriteArrayList<>();

        try {
            for (int i = 0; i < 2; i++) {
                executor.submit(() -> {
                    readyLatch.countDown();
                    try {
                        startLatch.await();
                        Booking req = new Booking();
                        req.setEventId(eventId);
                        req.setSeatId(seatId);
                        req.setIdempotencyKey(sharedIdempotencyKey);

                        Booking created = bookingService.createBooking(req);
                        returnedBookings.add(created);
                    } catch (Throwable t) {
                        unexpectedErrors.add(t);
                    } finally {
                        doneLatch.countDown();
                    }
                });
            }

            assertTrue(readyLatch.await(10, TimeUnit.SECONDS), "Worker threads failed to become ready");
            startLatch.countDown();
            assertTrue(doneLatch.await(20, TimeUnit.SECONDS), "Concurrent idempotent createBooking threads timed out");
        } finally {
            executor.shutdown();
            try {
                if (!executor.awaitTermination(5, TimeUnit.SECONDS)) {
                    executor.shutdownNow();
                }
            } catch (InterruptedException ie) {
                executor.shutdownNow();
                Thread.currentThread().interrupt();
            }
        }

        // Both requests must succeed with the same booking ID and zero 409 conflicts
        assertTrue(unexpectedErrors.isEmpty(), "Expected no errors/409 conflicts, but got: " + unexpectedErrors);
        assertEquals(2, returnedBookings.size(), "Both concurrent requests must return a Booking");

        Integer firstId = returnedBookings.get(0).getId();
        Integer secondId = returnedBookings.get(1).getId();
        assertNotNull(firstId);
        assertEquals(firstId, secondId, "Both concurrent idempotent requests must resolve to the same booking ID");
        assertEquals(sharedIdempotencyKey, returnedBookings.get(0).getIdempotencyKey());
        assertEquals(sharedIdempotencyKey, returnedBookings.get(1).getIdempotencyKey());

        // Exactly one booking row persisted in MySQL, seat is BOOKED, Redis lock acquired once
        List<Booking> allBookings = bookingRepository.findAll();
        assertEquals(1, allBookings.size(), "Only one booking record must exist in MySQL");
        assertEquals(firstId, allBookings.get(0).getId());
        assertEquals("PENDING", allBookings.get(0).getStatus());

        Seat reloadedSeat = seatRepository.findById(seatId).orElseThrow();
        assertEquals("BOOKED", reloadedSeat.getStatus());
        verify(seatLockService, times(1)).acquireLock(seatId);
        verify(seatLockService, never()).releaseLock(anyInt(), anyString());
    }

    @Test
    void createBooking_reuseIdempotencyKeyWithDifferentSeatOrEvent_throws409Conflict() {
        Event event1 = eventRepository.saveAndFlush(
                new Event(null, "Event 1", "English", "Hall A", "2026-12-31"));
        Event event2 = eventRepository.saveAndFlush(
                new Event(null, "Event 2", "English", "Hall B", "2026-12-31"));

        Seat seat1 = seatRepository.saveAndFlush(new Seat(null, event1.getId(), "A1", "AVAILABLE"));
        Seat seat2 = seatRepository.saveAndFlush(new Seat(null, event1.getId(), "A2", "AVAILABLE"));
        Seat seatOtherEvent = seatRepository.saveAndFlush(new Seat(null, event2.getId(), "B1", "AVAILABLE"));

        String key = "reuse-mismatch-key-1";

        Booking initial = new Booking();
        initial.setEventId(event1.getId());
        initial.setSeatId(seat1.getId());
        initial.setIdempotencyKey(key);
        Booking created = bookingService.createBooking(initial);
        assertNotNull(created.getId());

        // Reuse same key for a different seat in the same event -> 409 CONFLICT
        Booking differentSeatReq = new Booking();
        differentSeatReq.setEventId(event1.getId());
        differentSeatReq.setSeatId(seat2.getId());
        differentSeatReq.setIdempotencyKey(key);

        ResponseStatusException diffSeatEx = assertThrows(ResponseStatusException.class,
                () -> bookingService.createBooking(differentSeatReq));
        assertEquals(HttpStatus.CONFLICT, diffSeatEx.getStatusCode());

        // Reuse same key for a different event -> 409 CONFLICT
        Booking differentEventReq = new Booking();
        differentEventReq.setEventId(event2.getId());
        differentEventReq.setSeatId(seatOtherEvent.getId());
        differentEventReq.setIdempotencyKey(key);

        ResponseStatusException diffEventEx = assertThrows(ResponseStatusException.class,
                () -> bookingService.createBooking(differentEventReq));
        assertEquals(HttpStatus.CONFLICT, diffEventEx.getStatusCode());

        // Only the original booking exists and other seats remain AVAILABLE
        assertEquals(1, bookingRepository.findAll().size());
        assertEquals("AVAILABLE", seatRepository.findById(seat2.getId()).orElseThrow().getStatus());
        assertEquals("AVAILABLE", seatRepository.findById(seatOtherEvent.getId()).orElseThrow().getStatus());
    }

    @Test
    void createBooking_concurrentSameIdempotencyKeyDifferentSeats_oneSucceedsOtherGets409() throws Exception {
        Event event = eventRepository.saveAndFlush(
                new Event(null, "Concurrent Mismatch Event", "English", "Hall A", "2026-12-31"));
        Seat seat1 = seatRepository.saveAndFlush(new Seat(null, event.getId(), "A1", "AVAILABLE"));
        Seat seat2 = seatRepository.saveAndFlush(new Seat(null, event.getId(), "A2", "AVAILABLE"));

        final String sharedKey = "concurrent-diff-seat-key";
        final Integer eventId = event.getId();

        ExecutorService executor = Executors.newFixedThreadPool(2);
        CountDownLatch readyLatch = new CountDownLatch(2);
        CountDownLatch startLatch = new CountDownLatch(1);
        CountDownLatch doneLatch = new CountDownLatch(2);

        AtomicInteger successCount = new AtomicInteger(0);
        AtomicInteger conflictCount = new AtomicInteger(0);
        List<Throwable> unexpectedErrors = new CopyOnWriteArrayList<>();

        try {
            for (Integer targetSeatId : List.of(seat1.getId(), seat2.getId())) {
                executor.submit(() -> {
                    readyLatch.countDown();
                    try {
                        startLatch.await();
                        Booking req = new Booking();
                        req.setEventId(eventId);
                        req.setSeatId(targetSeatId);
                        req.setIdempotencyKey(sharedKey);
                        bookingService.createBooking(req);
                        successCount.incrementAndGet();
                    } catch (ResponseStatusException ex) {
                        if (ex.getStatusCode() == HttpStatus.CONFLICT) {
                            conflictCount.incrementAndGet();
                        } else {
                            unexpectedErrors.add(ex);
                        }
                    } catch (Throwable t) {
                        unexpectedErrors.add(t);
                    } finally {
                        doneLatch.countDown();
                    }
                });
            }

            assertTrue(readyLatch.await(10, TimeUnit.SECONDS), "Worker threads failed to become ready");
            startLatch.countDown();
            assertTrue(doneLatch.await(20, TimeUnit.SECONDS), "Concurrent threads timed out");
        } finally {
            executor.shutdown();
            try {
                if (!executor.awaitTermination(5, TimeUnit.SECONDS)) {
                    executor.shutdownNow();
                }
            } catch (InterruptedException ie) {
                executor.shutdownNow();
                Thread.currentThread().interrupt();
            }
        }

        assertTrue(unexpectedErrors.isEmpty(), "Unexpected errors: " + unexpectedErrors);
        assertEquals(1, successCount.get(), "Exactly one booking must succeed");
        assertEquals(1, conflictCount.get(), "Competing request on different seat must fail with 409 CONFLICT");
        assertEquals(1, bookingRepository.findAll().size(), "Only one booking record must exist in MySQL");
    }
}
