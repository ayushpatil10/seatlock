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

class BookingConfirmConcurrencyIntegrationTest extends AbstractMySqlIntegrationTest {

    private static final Logger log = LoggerFactory.getLogger(BookingConfirmConcurrencyIntegrationTest.class);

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
    void cleanBefore() {
        bookingRepository.deleteAll();
        seatRepository.deleteAll();
        eventRepository.deleteAll();
        log.info("Running concurrency test against isolated Testcontainers JDBC URL: {}", actualJdbcUrl);
    }

    @AfterEach
    void cleanAfter() {
        bookingRepository.deleteAll();
        seatRepository.deleteAll();
        eventRepository.deleteAll();
    }

    @Test
    void confirmBooking_twoConcurrentPendingBookingsSameSeat_onlyOneConfirmsOtherGets409() throws Exception {
        // 1. Seed and commit Event, BOOKED Seat, and two PENDING Bookings referencing the same seat
        Event event = eventRepository.saveAndFlush(
                new Event(null, "Testcontainers Concurrency Concert", "English", "Main Hall", "2026-12-31"));

        Seat seat = seatRepository.saveAndFlush(
                new Seat(null, event.getId(), "A1", "BOOKED"));

        Booking booking1 = new Booking();
        booking1.setEventId(event.getId());
        booking1.setSeatId(seat.getId());
        booking1.setStatus("PENDING");
        booking1.setIdempotencyKey("concurrent-confirm-key-1");
        booking1 = bookingRepository.saveAndFlush(booking1);

        Booking booking2 = new Booking();
        booking2.setEventId(event.getId());
        booking2.setSeatId(seat.getId());
        booking2.setStatus("PENDING");
        booking2.setIdempotencyKey("concurrent-confirm-key-2");
        booking2 = bookingRepository.saveAndFlush(booking2);

        final Integer booking1Id = booking1.getId();
        final Integer booking2Id = booking2.getId();
        assertNotNull(booking1Id);
        assertNotNull(booking2Id);

        // 2. Launch two worker threads simultaneously against real MySQL InnoDB transactions
        ExecutorService executor = Executors.newFixedThreadPool(2);
        CountDownLatch readyLatch = new CountDownLatch(2);
        CountDownLatch startLatch = new CountDownLatch(1);
        CountDownLatch doneLatch = new CountDownLatch(2);

        AtomicInteger successCount = new AtomicInteger(0);
        AtomicInteger conflictCount = new AtomicInteger(0);
        List<Integer> confirmedIds = new CopyOnWriteArrayList<>();
        List<Throwable> unexpectedErrors = new CopyOnWriteArrayList<>();

        List<Integer> targetBookingIds = List.of(booking1Id, booking2Id);

        try {
            for (Integer targetBookingId : targetBookingIds) {
                executor.submit(() -> {
                    readyLatch.countDown();
                    try {
                        startLatch.await();
                        Booking confirmed = bookingService.confirmBooking(targetBookingId);
                        successCount.incrementAndGet();
                        confirmedIds.add(confirmed.getId());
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
            assertTrue(doneLatch.await(20, TimeUnit.SECONDS), "Concurrent confirmation threads timed out");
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

        // 3. Verify mutual exclusion outcomes
        assertTrue(unexpectedErrors.isEmpty(), "Unexpected errors or deadlocks occurred: " + unexpectedErrors);
        assertEquals(1, successCount.get(), "Exactly one confirmation must succeed");
        assertEquals(1, conflictCount.get(), "Exactly one competing confirmation must fail with HTTP 409 CONFLICT");
        assertEquals(1, confirmedIds.size());

        // 4. Verify persisted MySQL database state
        Booking reloaded1 = bookingRepository.findById(booking1Id).orElseThrow();
        Booking reloaded2 = bookingRepository.findById(booking2Id).orElseThrow();
        Seat reloadedSeat = seatRepository.findById(seat.getId()).orElseThrow();

        List<String> finalStatuses = List.of(reloaded1.getStatus(), reloaded2.getStatus());
        long confirmedInDb = finalStatuses.stream().filter("CONFIRMED"::equals).count();
        long pendingInDb = finalStatuses.stream().filter("PENDING"::equals).count();

        assertEquals(1, confirmedInDb, "Exactly one booking in MySQL must have status CONFIRMED");
        assertEquals(1, pendingInDb, "The other booking in MySQL must remain PENDING");
        assertEquals("BOOKED", reloadedSeat.getStatus(), "Seat status in MySQL must remain BOOKED");
    }
}
