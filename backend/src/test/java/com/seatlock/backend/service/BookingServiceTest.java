package com.seatlock.backend.service;

import com.seatlock.backend.model.Booking;
import com.seatlock.backend.model.Seat;
import com.seatlock.backend.repository.BookingRepository;
import com.seatlock.backend.repository.EventRepository;
import com.seatlock.backend.repository.SeatRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class BookingServiceTest {

    @Mock
    private BookingRepository bookingRepository;

    @Mock
    private SeatRepository seatRepository;

    @Mock
    private SeatLockService seatLockService;

    @Mock
    private EventRepository eventRepository;

    private TestPlatformTransactionManager transactionManager;

    private BookingService bookingService;

    private Booking validBooking;
    private Seat availableSeat;

    private static class TestPlatformTransactionManager extends AbstractPlatformTransactionManager {
        private int beginCount = 0;
        private int commitCount = 0;
        private int rollbackCount = 0;
        private boolean failOnCommit = false;

        @Override
        protected Object doGetTransaction() {
            return new Object();
        }

        @Override
        protected void doBegin(Object transaction, TransactionDefinition definition) {
            beginCount++;
        }

        @Override
        protected void doCommit(DefaultTransactionStatus status) {
            if (failOnCommit) {
                throw new TransactionSystemException("Simulated database commit failure");
            }
            commitCount++;
        }

        @Override
        protected void doRollback(DefaultTransactionStatus status) {
            rollbackCount++;
        }
    }

    @BeforeEach
    void setUp() {
        transactionManager = new TestPlatformTransactionManager();
        bookingService = new BookingService(
                bookingRepository,
                seatRepository,
                seatLockService,
                eventRepository,
                transactionManager);

        validBooking = new Booking();
        validBooking.setSeatId(1);
        validBooking.setEventId(10);
        validBooking.setIdempotencyKey("idem-key-1");

        availableSeat = new Seat(1, 10, "A1", "AVAILABLE");
    }

    // --- createBooking tests ---

    @Test
    void createBooking_seatNotFound_throws404() {
        when(bookingRepository.findByIdempotencyKey("idem-key-1")).thenReturn(Optional.empty());
        when(seatRepository.findByIdForUpdate(1)).thenReturn(Optional.empty());

        ResponseStatusException ex = assertThrows(ResponseStatusException.class,
                () -> bookingService.createBooking(validBooking));

        assertEquals(404, ex.getStatusCode().value());
        assertTrue(ex.getReason().contains("Seat not found"));
    }

    @Test
    void createBooking_eventNotFound_throws404() {
        when(bookingRepository.findByIdempotencyKey("idem-key-1")).thenReturn(Optional.empty());
        when(seatRepository.findByIdForUpdate(1)).thenReturn(Optional.of(availableSeat));
        when(eventRepository.existsById(10)).thenReturn(false);

        ResponseStatusException ex = assertThrows(ResponseStatusException.class,
                () -> bookingService.createBooking(validBooking));

        assertEquals(404, ex.getStatusCode().value());
        assertTrue(ex.getReason().contains("Event not found"));
    }

    @Test
    void createBooking_seatNotBelongToEvent_throws400() {
        validBooking.setEventId(99); // different from seat's eventId (10)
        when(bookingRepository.findByIdempotencyKey("idem-key-1")).thenReturn(Optional.empty());
        when(seatRepository.findByIdForUpdate(1)).thenReturn(Optional.of(availableSeat));
        when(eventRepository.existsById(99)).thenReturn(true);

        ResponseStatusException ex = assertThrows(ResponseStatusException.class,
                () -> bookingService.createBooking(validBooking));

        assertEquals(400, ex.getStatusCode().value());
        assertTrue(ex.getReason().contains("Seat does not belong to this event"));
    }

    @Test
    void createBooking_seatAlreadyBooked_throws409() {
        availableSeat.setStatus("BOOKED");
        when(bookingRepository.findByIdempotencyKey("idem-key-1")).thenReturn(Optional.empty());
        when(seatRepository.findByIdForUpdate(1)).thenReturn(Optional.of(availableSeat));
        when(eventRepository.existsById(10)).thenReturn(true);

        ResponseStatusException ex = assertThrows(ResponseStatusException.class,
                () -> bookingService.createBooking(validBooking));

        assertEquals(409, ex.getStatusCode().value());
        assertTrue(ex.getReason().contains("Seat is already booked"));
    }

    @Test
    void createBooking_redisLockFails_throws409() {
        when(bookingRepository.findByIdempotencyKey("idem-key-1")).thenReturn(Optional.empty());
        when(seatRepository.findByIdForUpdate(1)).thenReturn(Optional.of(availableSeat));
        when(eventRepository.existsById(10)).thenReturn(true);
        when(seatLockService.acquireLock(1)).thenReturn(null);

        ResponseStatusException ex = assertThrows(ResponseStatusException.class,
                () -> bookingService.createBooking(validBooking));

        assertEquals(409, ex.getStatusCode().value());
        assertTrue(ex.getReason().contains("Seat is already locked"));
    }

    @Test
    void createBooking_happyPath_returnsPendingBooking() {
        when(bookingRepository.findByIdempotencyKey("idem-key-1")).thenReturn(Optional.empty());
        when(seatRepository.findByIdForUpdate(1)).thenReturn(Optional.of(availableSeat));
        when(eventRepository.existsById(10)).thenReturn(true);
        when(seatLockService.acquireLock(1)).thenReturn("token-1");

        Booking savedBooking = new Booking(1, 1, 10, "PENDING", null, "idem-key-1");
        when(bookingRepository.saveAndFlush(any(Booking.class))).thenReturn(savedBooking);

        Booking result = bookingService.createBooking(validBooking);

        assertEquals("PENDING", result.getStatus());
        assertEquals(1, result.getId());
        assertEquals("token-1", validBooking.getLockToken());
        verify(seatRepository).save(availableSeat);
        assertEquals("BOOKED", availableSeat.getStatus());
        verify(seatLockService, never()).releaseLock(anyInt(), anyString());
    }

    @Test
    void createBooking_existingIdempotencyKeySamePayload_returnsOriginalBooking() {
        Booking existing = new Booking(42, 1, 10, "PENDING", LocalDateTime.now(), "idem-key-1");
        when(bookingRepository.findByIdempotencyKey("idem-key-1")).thenReturn(Optional.of(existing));

        Booking result = bookingService.createBooking(validBooking);

        assertEquals(42, result.getId());
        assertEquals("idem-key-1", result.getIdempotencyKey());
        assertEquals(0, transactionManager.beginCount);
        verify(seatRepository, never()).findByIdForUpdate(anyInt());
        verifyNoInteractions(seatLockService);
    }

    @Test
    void createBooking_existingIdempotencyKeyDifferentSeat_throws409() {
        Booking existing = new Booking(42, 2, 10, "PENDING", LocalDateTime.now(), "idem-key-1");
        when(bookingRepository.findByIdempotencyKey("idem-key-1")).thenReturn(Optional.of(existing));

        ResponseStatusException ex = assertThrows(ResponseStatusException.class,
                () -> bookingService.createBooking(validBooking));

        assertEquals(409, ex.getStatusCode().value());
        assertTrue(ex.getReason().contains("different seat or event"));
        verify(seatRepository, never()).findByIdForUpdate(anyInt());
    }

    @Test
    void createBooking_existingIdempotencyKeyDifferentEvent_throws409() {
        Booking existing = new Booking(42, 1, 99, "PENDING", LocalDateTime.now(), "idem-key-1");
        when(bookingRepository.findByIdempotencyKey("idem-key-1")).thenReturn(Optional.of(existing));

        ResponseStatusException ex = assertThrows(ResponseStatusException.class,
                () -> bookingService.createBooking(validBooking));

        assertEquals(409, ex.getStatusCode().value());
        assertTrue(ex.getReason().contains("different seat or event"));
        verify(seatRepository, never()).findByIdForUpdate(anyInt());
    }

    @Test
    void createBooking_doubleCheckIdempotencyAfterLock_returnsOriginalBooking() {
        Booking existing = new Booking(77, 1, 10, "PENDING", LocalDateTime.now(), "idem-key-1");
        when(bookingRepository.findByIdempotencyKey("idem-key-1"))
                .thenReturn(Optional.empty())
                .thenReturn(Optional.of(existing));
        when(seatRepository.findByIdForUpdate(1)).thenReturn(Optional.of(availableSeat));

        Booking result = bookingService.createBooking(validBooking);

        assertEquals(77, result.getId());
        verify(seatRepository).findByIdForUpdate(1);
        verify(bookingRepository, never()).saveAndFlush(any(Booking.class));
        verifyNoInteractions(seatLockService);
    }

    @Test
    void constructor_nullTransactionManager_throwsNullPointerException() {
        NullPointerException ex = assertThrows(NullPointerException.class,
                () -> new BookingService(
                        bookingRepository,
                        seatRepository,
                        seatLockService,
                        eventRepository,
                        null));
        assertTrue(ex.getMessage().contains("transactionManager"));
    }

    @Test
    void createBooking_activeOuterTransaction_throwsIllegalStateException() {
        TransactionSynchronizationManager.setActualTransactionActive(true);
        try {
            IllegalStateException ex = assertThrows(IllegalStateException.class,
                    () -> bookingService.createBooking(validBooking));
            assertTrue(ex.getMessage().contains("active outer transaction"));
            verifyNoInteractions(bookingRepository, seatRepository, seatLockService, eventRepository);
            assertEquals(0, transactionManager.beginCount);
        } finally {
            TransactionSynchronizationManager.setActualTransactionActive(false);
        }
    }

    @Test
    void createBooking_concurrentDataIntegrityViolation_unlocksRedisAndThrows409() {
        when(bookingRepository.findByIdempotencyKey("idem-key-1")).thenReturn(Optional.empty());
        when(seatRepository.findByIdForUpdate(1)).thenReturn(Optional.of(availableSeat));
        when(eventRepository.existsById(10)).thenReturn(true);
        when(seatLockService.acquireLock(1)).thenReturn("token-1");
        when(bookingRepository.saveAndFlush(any(Booking.class)))
                .thenThrow(new DataIntegrityViolationException("Duplicate entry for idempotency_key"));

        ResponseStatusException ex = assertThrows(ResponseStatusException.class,
                () -> bookingService.createBooking(validBooking));

        assertEquals(409, ex.getStatusCode().value());
        verify(seatLockService, times(1)).releaseLock(1, "token-1");
        assertEquals(1, transactionManager.beginCount);
        assertEquals(0, transactionManager.commitCount);
        assertEquals(1, transactionManager.rollbackCount);
    }

    @Test
    void createBooking_executesWriteOperationInsideTransactionTemplate() {
        when(bookingRepository.findByIdempotencyKey("idem-key-1")).thenReturn(Optional.empty());
        when(seatRepository.findByIdForUpdate(1)).thenReturn(Optional.of(availableSeat));
        when(eventRepository.existsById(10)).thenReturn(true);
        when(seatLockService.acquireLock(1)).thenReturn("token-1");
        when(bookingRepository.saveAndFlush(any(Booking.class))).thenAnswer(inv -> {
            assertTrue(TransactionSynchronizationManager.isActualTransactionActive(),
                    "Write operation must run inside an active TransactionTemplate transaction");
            return new Booking(1, 1, 10, "PENDING", LocalDateTime.now(), "idem-key-1");
        });

        Booking result = bookingService.createBooking(validBooking);

        assertEquals(1, result.getId());
        assertEquals(1, transactionManager.beginCount);
        assertEquals(1, transactionManager.commitCount);
        assertEquals(0, transactionManager.rollbackCount);
        verify(seatLockService, never()).releaseLock(anyInt(), anyString());
    }

    @Test
    void createBooking_runtimeFlushFailure_releasesRedisLock() {
        when(bookingRepository.findByIdempotencyKey("idem-key-1")).thenReturn(Optional.empty());
        when(seatRepository.findByIdForUpdate(1)).thenReturn(Optional.of(availableSeat));
        when(eventRepository.existsById(10)).thenReturn(true);
        when(seatLockService.acquireLock(1)).thenReturn("token-flush");
        when(bookingRepository.saveAndFlush(any(Booking.class)))
                .thenThrow(new RuntimeException("Simulated DB flush error"));

        RuntimeException ex = assertThrows(RuntimeException.class,
                () -> bookingService.createBooking(validBooking));

        assertTrue(ex.getMessage().contains("Simulated DB flush error"));
        verify(seatLockService, times(1)).releaseLock(1, "token-flush");
        assertEquals(1, transactionManager.rollbackCount);
        assertEquals(0, transactionManager.commitCount);
    }

    @Test
    void createBooking_commitFailure_releasesRedisLock() {
        transactionManager.failOnCommit = true;
        when(bookingRepository.findByIdempotencyKey("idem-key-1")).thenReturn(Optional.empty());
        when(seatRepository.findByIdForUpdate(1)).thenReturn(Optional.of(availableSeat));
        when(eventRepository.existsById(10)).thenReturn(true);
        when(seatLockService.acquireLock(1)).thenReturn("token-commit-fail");
        when(bookingRepository.saveAndFlush(any(Booking.class)))
                .thenReturn(new Booking(1, 1, 10, "PENDING", LocalDateTime.now(), "idem-key-1"));

        assertThrows(TransactionSystemException.class,
                () -> bookingService.createBooking(validBooking));

        verify(seatLockService, times(1)).releaseLock(1, "token-commit-fail");
    }

    @Test
    void createBooking_rollbackCleanupThrows_doesNotMaskOriginalException() {
        when(bookingRepository.findByIdempotencyKey("idem-key-1")).thenReturn(Optional.empty());
        when(seatRepository.findByIdForUpdate(1)).thenReturn(Optional.of(availableSeat));
        when(eventRepository.existsById(10)).thenReturn(true);
        when(seatLockService.acquireLock(1)).thenReturn("token-err");
        when(bookingRepository.saveAndFlush(any(Booking.class)))
                .thenThrow(new IllegalStateException("Original DB write failure"));
        doThrow(new RuntimeException("Redis down")).when(seatLockService).releaseLock(1, "token-err");

        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> bookingService.createBooking(validBooking));

        assertEquals("Original DB write failure", ex.getMessage());
        verify(seatLockService, times(1)).releaseLock(1, "token-err");
    }

    @Test
    void cancelBooking_insideTransactionCommit_releasesOwnedRedisToken() {
        Booking pending = new Booking(1, 1, 10, "PENDING", LocalDateTime.now(), "key-tx-cancel");
        pending.setLockToken("token-tx-cancel");
        Seat bookedSeat = new Seat(1, 10, "A1", "BOOKED");

        when(bookingRepository.findByIdForUpdate(1)).thenReturn(Optional.of(pending));
        when(seatRepository.findByIdForUpdate(1)).thenReturn(Optional.of(bookedSeat));
        when(bookingRepository.existsBySeatIdAndStatusInAndIdNot(1, List.of("CONFIRMED", "PENDING"), 1))
                .thenReturn(false);
        when(bookingRepository.save(any(Booking.class))).thenAnswer(inv -> inv.getArgument(0));

        TransactionTemplate template = new TransactionTemplate(transactionManager);
        template.execute(status -> bookingService.cancelBooking(1));

        assertEquals(1, transactionManager.commitCount);
        verify(seatLockService, times(1)).releaseLock(1, "token-tx-cancel");
    }

    @Test
    void cancelBooking_transactionRollback_retainsRedisLock() {
        Booking pending = new Booking(1, 1, 10, "PENDING", LocalDateTime.now(), "key-tx-cancel-rb");
        pending.setLockToken("token-tx-cancel-rb");
        Seat bookedSeat = new Seat(1, 10, "A1", "BOOKED");

        when(bookingRepository.findByIdForUpdate(1)).thenReturn(Optional.of(pending));
        when(seatRepository.findByIdForUpdate(1)).thenReturn(Optional.of(bookedSeat));
        when(bookingRepository.existsBySeatIdAndStatusInAndIdNot(1, List.of("CONFIRMED", "PENDING"), 1))
                .thenReturn(false);
        when(bookingRepository.save(any(Booking.class)))
                .thenThrow(new RuntimeException("DB save failure"));

        TransactionTemplate template = new TransactionTemplate(transactionManager);
        assertThrows(RuntimeException.class,
                () -> template.execute(status -> bookingService.cancelBooking(1)));

        assertEquals(1, transactionManager.rollbackCount);
        verify(seatLockService, never()).releaseLock(anyInt(), anyString());
    }

    @Test
    void cancelBooking_commitFailure_retainsRedisLock() {
        transactionManager.failOnCommit = true;
        Booking pending = new Booking(1, 1, 10, "PENDING", LocalDateTime.now(), "key-tx-cancel-cf");
        pending.setLockToken("token-tx-cancel-cf");
        Seat bookedSeat = new Seat(1, 10, "A1", "BOOKED");

        when(bookingRepository.findByIdForUpdate(1)).thenReturn(Optional.of(pending));
        when(seatRepository.findByIdForUpdate(1)).thenReturn(Optional.of(bookedSeat));
        when(bookingRepository.existsBySeatIdAndStatusInAndIdNot(1, List.of("CONFIRMED", "PENDING"), 1))
                .thenReturn(false);
        when(bookingRepository.save(any(Booking.class))).thenAnswer(inv -> inv.getArgument(0));

        TransactionTemplate template = new TransactionTemplate(transactionManager);
        assertThrows(TransactionSystemException.class,
                () -> template.execute(status -> bookingService.cancelBooking(1)));

        verify(seatLockService, never()).releaseLock(anyInt(), anyString());
    }

    @Test
    void expireBooking_insideTransactionCommit_releasesOwnedRedisToken() {
        Booking pending = new Booking(1, 1, 10, "PENDING", LocalDateTime.now().minusMinutes(15), "key-tx-exp");
        pending.setLockToken("token-tx-exp");
        Seat bookedSeat = new Seat(1, 10, "A1", "BOOKED");

        when(bookingRepository.findByIdForUpdate(1)).thenReturn(Optional.of(pending));
        when(seatRepository.findByIdForUpdate(1)).thenReturn(Optional.of(bookedSeat));
        when(bookingRepository.existsBySeatIdAndStatusInAndIdNot(1, List.of("CONFIRMED", "PENDING"), 1))
                .thenReturn(false);
        when(bookingRepository.save(any(Booking.class))).thenAnswer(inv -> inv.getArgument(0));

        TransactionTemplate template = new TransactionTemplate(transactionManager);
        template.execute(status -> bookingService.expireBooking(1));

        assertEquals(1, transactionManager.commitCount);
        verify(seatLockService, times(1)).releaseLock(1, "token-tx-exp");
    }

    @Test
    void expireBooking_transactionRollback_retainsRedisLock() {
        Booking pending = new Booking(1, 1, 10, "PENDING", LocalDateTime.now().minusMinutes(15), "key-tx-exp-rb");
        pending.setLockToken("token-tx-exp-rb");
        Seat bookedSeat = new Seat(1, 10, "A1", "BOOKED");

        when(bookingRepository.findByIdForUpdate(1)).thenReturn(Optional.of(pending));
        when(seatRepository.findByIdForUpdate(1)).thenReturn(Optional.of(bookedSeat));
        when(bookingRepository.existsBySeatIdAndStatusInAndIdNot(1, List.of("CONFIRMED", "PENDING"), 1))
                .thenReturn(false);
        when(bookingRepository.save(any(Booking.class)))
                .thenThrow(new RuntimeException("DB save failure"));

        TransactionTemplate template = new TransactionTemplate(transactionManager);
        assertThrows(RuntimeException.class,
                () -> template.execute(status -> bookingService.expireBooking(1)));

        assertEquals(1, transactionManager.rollbackCount);
        verify(seatLockService, never()).releaseLock(anyInt(), anyString());
    }

    @Test
    void expireBooking_commitFailure_retainsRedisLock() {
        transactionManager.failOnCommit = true;
        Booking pending = new Booking(1, 1, 10, "PENDING", LocalDateTime.now().minusMinutes(15), "key-tx-exp-cf");
        pending.setLockToken("token-tx-exp-cf");
        Seat bookedSeat = new Seat(1, 10, "A1", "BOOKED");

        when(bookingRepository.findByIdForUpdate(1)).thenReturn(Optional.of(pending));
        when(seatRepository.findByIdForUpdate(1)).thenReturn(Optional.of(bookedSeat));
        when(bookingRepository.existsBySeatIdAndStatusInAndIdNot(1, List.of("CONFIRMED", "PENDING"), 1))
                .thenReturn(false);
        when(bookingRepository.save(any(Booking.class))).thenAnswer(inv -> inv.getArgument(0));

        TransactionTemplate template = new TransactionTemplate(transactionManager);
        assertThrows(TransactionSystemException.class,
                () -> template.execute(status -> bookingService.expireBooking(1)));

        verify(seatLockService, never()).releaseLock(anyInt(), anyString());
    }

    // --- getBookingById tests ---

    @Test
    void getBookingById_notFound_throws404() {
        when(bookingRepository.findById(999)).thenReturn(Optional.empty());

        ResponseStatusException ex = assertThrows(ResponseStatusException.class,
                () -> bookingService.getBookingById(999));

        assertEquals(404, ex.getStatusCode().value());
        assertTrue(ex.getReason().contains("Booking not found"));
    }

    // --- confirmBooking tests ---

    @Test
    void confirmBooking_pendingWithin10Minutes_succeeds() {
        LocalDateTime recentTime = LocalDateTime.now().minusMinutes(5);
        Booking pending = new Booking(1, 1, 10, "PENDING", recentTime, "key-confirm");

        when(bookingRepository.findByIdForUpdate(1)).thenReturn(Optional.of(pending));
        when(seatRepository.findByIdForUpdate(1)).thenReturn(Optional.of(availableSeat));
        when(bookingRepository.save(any(Booking.class))).thenAnswer(invocation -> invocation.getArgument(0));

        Booking result = bookingService.confirmBooking(1);

        assertEquals("CONFIRMED", result.getStatus());
        verify(seatRepository).findByIdForUpdate(1);
        verify(bookingRepository).save(pending);
        verifyNoInteractions(seatLockService);
        verify(seatRepository, never()).save(any(Seat.class));
    }

    @Test
    void confirmBooking_expiredHold_throws400() {
        LocalDateTime expiredTime = LocalDateTime.now().minusMinutes(11);
        Booking pending = new Booking(1, 1, 10, "PENDING", expiredTime, "key-expired-hold");

        when(bookingRepository.findByIdForUpdate(1)).thenReturn(Optional.of(pending));

        ResponseStatusException ex = assertThrows(ResponseStatusException.class,
                () -> bookingService.confirmBooking(1));

        assertEquals(400, ex.getStatusCode().value());
        assertTrue(ex.getReason().contains("Booking hold has expired"));
        verify(bookingRepository, never()).save(any(Booking.class));
    }

    @Test
    void confirmBooking_confirmedBooking_throws409() {
        Booking confirmed = new Booking(1, 1, 10, "CONFIRMED", LocalDateTime.now().minusMinutes(2), "key-conf");

        when(bookingRepository.findByIdForUpdate(1)).thenReturn(Optional.of(confirmed));

        ResponseStatusException ex = assertThrows(ResponseStatusException.class,
                () -> bookingService.confirmBooking(1));

        assertEquals(409, ex.getStatusCode().value());
        assertTrue(ex.getReason().contains("Only PENDING bookings can be confirmed"));
        verify(bookingRepository, never()).save(any(Booking.class));
    }

    @Test
    void confirmBooking_cancelledBooking_throws409() {
        Booking cancelled = new Booking(1, 1, 10, "CANCELLED", LocalDateTime.now().minusMinutes(2), "key-canc");

        when(bookingRepository.findByIdForUpdate(1)).thenReturn(Optional.of(cancelled));

        ResponseStatusException ex = assertThrows(ResponseStatusException.class,
                () -> bookingService.confirmBooking(1));

        assertEquals(409, ex.getStatusCode().value());
        assertTrue(ex.getReason().contains("Only PENDING bookings can be confirmed"));
        verify(bookingRepository, never()).save(any(Booking.class));
    }

    @Test
    void confirmBooking_expiredBooking_throws409() {
        Booking expired = new Booking(1, 1, 10, "EXPIRED", LocalDateTime.now().minusMinutes(15), "key-exp");

        when(bookingRepository.findByIdForUpdate(1)).thenReturn(Optional.of(expired));

        ResponseStatusException ex = assertThrows(ResponseStatusException.class,
                () -> bookingService.confirmBooking(1));

        assertEquals(409, ex.getStatusCode().value());
        assertTrue(ex.getReason().contains("Only PENDING bookings can be confirmed"));
        verify(bookingRepository, never()).save(any(Booking.class));
    }

    @Test
    void confirmBooking_notFound_throws404() {
        when(bookingRepository.findByIdForUpdate(999)).thenReturn(Optional.empty());

        ResponseStatusException ex = assertThrows(ResponseStatusException.class,
                () -> bookingService.confirmBooking(999));

        assertEquals(404, ex.getStatusCode().value());
        assertTrue(ex.getReason().contains("Booking not found"));
        verify(bookingRepository, never()).save(any(Booking.class));
    }

    @Test
    void confirmBooking_nullCreatedAt_throws400() {
        Booking pendingNullDate = new Booking(1, 1, 10, "PENDING", null, "key-confirm-null");
        when(bookingRepository.findByIdForUpdate(1)).thenReturn(Optional.of(pendingNullDate));

        ResponseStatusException ex = assertThrows(ResponseStatusException.class,
                () -> bookingService.confirmBooking(1));

        assertEquals(400, ex.getStatusCode().value());
        assertTrue(ex.getReason().contains("creation timestamp is missing"));
        verify(bookingRepository, never()).save(any(Booking.class));
    }

    @Test
    void confirmBooking_seatAlreadyConfirmedByAnotherBooking_throws409() {
        LocalDateTime recentTime = LocalDateTime.now().minusMinutes(2);
        Booking pending = new Booking(1, 1, 10, "PENDING", recentTime, "key-confirm-conflict");
        when(bookingRepository.findByIdForUpdate(1)).thenReturn(Optional.of(pending));
        when(seatRepository.findByIdForUpdate(1)).thenReturn(Optional.of(availableSeat));
        when(bookingRepository.existsBySeatIdAndStatusInAndIdNot(1, List.of("CONFIRMED"), 1)).thenReturn(true);

        ResponseStatusException ex = assertThrows(ResponseStatusException.class,
                () -> bookingService.confirmBooking(1));

        assertEquals(409, ex.getStatusCode().value());
        assertTrue(ex.getReason().contains("Seat is already confirmed by another booking"));
        verify(seatRepository).findByIdForUpdate(1);
        verify(bookingRepository, never()).save(any(Booking.class));
    }

    @Test
    void confirmBooking_seatNotFound_throws404() {
        LocalDateTime recentTime = LocalDateTime.now().minusMinutes(2);
        Booking pending = new Booking(1, 1, 10, "PENDING", recentTime, "key-seat-404");
        when(bookingRepository.findByIdForUpdate(1)).thenReturn(Optional.of(pending));
        when(seatRepository.findByIdForUpdate(1)).thenReturn(Optional.empty());

        ResponseStatusException ex = assertThrows(ResponseStatusException.class,
                () -> bookingService.confirmBooking(1));

        assertEquals(404, ex.getStatusCode().value());
        assertTrue(ex.getReason().contains("Seat not found"));
        verify(bookingRepository, never()).save(any(Booking.class));
    }

    @Test
    void confirmBooking_acquiresSeatPessimisticLock() {
        LocalDateTime recentTime = LocalDateTime.now().minusMinutes(3);
        Booking pending = new Booking(1, 1, 10, "PENDING", recentTime, "key-lock");
        when(bookingRepository.findByIdForUpdate(1)).thenReturn(Optional.of(pending));
        when(seatRepository.findByIdForUpdate(1)).thenReturn(Optional.of(availableSeat));
        when(bookingRepository.save(any(Booking.class))).thenAnswer(invocation -> invocation.getArgument(0));

        bookingService.confirmBooking(1);

        verify(seatRepository).findByIdForUpdate(1);
    }

    @Test
    void confirmBooking_seatBelongsToDifferentEvent_throws400AndDoesNotSave() {
        LocalDateTime recentTime = LocalDateTime.now().minusMinutes(3);
        Booking pending = new Booking(1, 1, 10, "PENDING", recentTime, "key-confirm-mismatch");
        Seat seatDifferentEvent = new Seat(1, 99, "A1", "BOOKED");

        when(bookingRepository.findByIdForUpdate(1)).thenReturn(Optional.of(pending));
        when(seatRepository.findByIdForUpdate(1)).thenReturn(Optional.of(seatDifferentEvent));

        ResponseStatusException ex = assertThrows(ResponseStatusException.class,
                () -> bookingService.confirmBooking(1));

        assertEquals(400, ex.getStatusCode().value());
        assertTrue(ex.getReason().contains("Seat does not belong to this event"));
        assertEquals("PENDING", pending.getStatus());
        verify(bookingRepository, never()).existsBySeatIdAndStatusInAndIdNot(anyInt(), anyList(), anyInt());
        verify(bookingRepository, never()).save(any(Booking.class));
    }

    // --- expireBooking tests ---

    @Test
    void expireBooking_pendingOlderThan10Minutes_succeeds() {
        LocalDateTime oldTime = LocalDateTime.now().minusMinutes(11);
        Booking pending = new Booking(1, 1, 10, "PENDING", oldTime, "key-expire");
        pending.setLockToken("token-expire");
        Seat bookedSeat = new Seat(1, 10, "A1", "BOOKED");

        when(bookingRepository.findByIdForUpdate(1)).thenReturn(Optional.of(pending));
        when(seatRepository.findByIdForUpdate(1)).thenReturn(Optional.of(bookedSeat));
        when(bookingRepository.save(any(Booking.class))).thenAnswer(invocation -> invocation.getArgument(0));

        Booking result = bookingService.expireBooking(1);

        assertEquals("EXPIRED", result.getStatus());
        assertEquals("AVAILABLE", bookedSeat.getStatus());
        verify(seatLockService).releaseLock(1, "token-expire");
        verify(seatRepository).save(bookedSeat);
        verify(bookingRepository).save(pending);
    }

    @Test
    void expireBooking_within10MinuteWindow_throws400() {
        LocalDateTime recentTime = LocalDateTime.now().minusMinutes(5);
        Booking pending = new Booking(1, 1, 10, "PENDING", recentTime, "key-recent");

        when(bookingRepository.findByIdForUpdate(1)).thenReturn(Optional.of(pending));

        ResponseStatusException ex = assertThrows(ResponseStatusException.class,
                () -> bookingService.expireBooking(1));

        assertEquals(400, ex.getStatusCode().value());
        assertTrue(ex.getReason().contains("Booking hold period has not yet expired"));
        verify(seatRepository, never()).findByIdForUpdate(anyInt());
        verify(seatRepository, never()).save(any(Seat.class));
        verify(seatLockService, never()).releaseLock(anyInt(), anyString());
        verify(bookingRepository, never()).save(any(Booking.class));
    }

    @Test
    void expireBooking_confirmedBooking_throws409() {
        Booking confirmed = new Booking(1, 1, 10, "CONFIRMED", LocalDateTime.now().minusMinutes(15), "key-c-exp");

        when(bookingRepository.findByIdForUpdate(1)).thenReturn(Optional.of(confirmed));

        ResponseStatusException ex = assertThrows(ResponseStatusException.class,
                () -> bookingService.expireBooking(1));

        assertEquals(409, ex.getStatusCode().value());
        assertTrue(ex.getReason().contains("Only PENDING bookings can be expired"));
        verify(seatRepository, never()).findByIdForUpdate(anyInt());
        verify(seatRepository, never()).save(any(Seat.class));
        verify(seatLockService, never()).releaseLock(anyInt(), anyString());
        verify(bookingRepository, never()).save(any(Booking.class));
    }

    @Test
    void expireBooking_cancelledBooking_throws409() {
        Booking cancelled = new Booking(1, 1, 10, "CANCELLED", LocalDateTime.now().minusMinutes(15), "key-can-exp");

        when(bookingRepository.findByIdForUpdate(1)).thenReturn(Optional.of(cancelled));

        ResponseStatusException ex = assertThrows(ResponseStatusException.class,
                () -> bookingService.expireBooking(1));

        assertEquals(409, ex.getStatusCode().value());
        assertTrue(ex.getReason().contains("Only PENDING bookings can be expired"));
        verify(seatRepository, never()).findByIdForUpdate(anyInt());
        verify(seatRepository, never()).save(any(Seat.class));
        verify(seatLockService, never()).releaseLock(anyInt(), anyString());
        verify(bookingRepository, never()).save(any(Booking.class));
    }

    @Test
    void expireBooking_alreadyExpired_throws409() {
        Booking expired = new Booking(1, 1, 10, "EXPIRED", LocalDateTime.now().minusMinutes(20), "key-alr-exp");

        when(bookingRepository.findByIdForUpdate(1)).thenReturn(Optional.of(expired));

        ResponseStatusException ex = assertThrows(ResponseStatusException.class,
                () -> bookingService.expireBooking(1));

        assertEquals(409, ex.getStatusCode().value());
        assertTrue(ex.getReason().contains("Only PENDING bookings can be expired"));
        verify(seatRepository, never()).findByIdForUpdate(anyInt());
        verify(seatRepository, never()).save(any(Seat.class));
        verify(seatLockService, never()).releaseLock(anyInt(), anyString());
        verify(bookingRepository, never()).save(any(Booking.class));
    }

    @Test
    void expireBooking_notFound_throws404() {
        when(bookingRepository.findByIdForUpdate(999)).thenReturn(Optional.empty());

        ResponseStatusException ex = assertThrows(ResponseStatusException.class,
                () -> bookingService.expireBooking(999));

        assertEquals(404, ex.getStatusCode().value());
        assertTrue(ex.getReason().contains("Booking not found"));
        verify(seatRepository, never()).findByIdForUpdate(anyInt());
        verify(seatRepository, never()).save(any(Seat.class));
        verify(seatLockService, never()).releaseLock(anyInt(), anyString());
        verify(bookingRepository, never()).save(any(Booking.class));
    }

    @Test
    void expireBooking_seatNotFound_throws404() {
        LocalDateTime oldTime = LocalDateTime.now().minusMinutes(12);
        Booking pending = new Booking(1, 1, 10, "PENDING", oldTime, "key-no-seat");

        when(bookingRepository.findByIdForUpdate(1)).thenReturn(Optional.of(pending));
        when(seatRepository.findByIdForUpdate(1)).thenReturn(Optional.empty());

        ResponseStatusException ex = assertThrows(ResponseStatusException.class,
                () -> bookingService.expireBooking(1));

        assertEquals(404, ex.getStatusCode().value());
        assertTrue(ex.getReason().contains("Seat not found"));
        verify(seatLockService, never()).releaseLock(anyInt(), anyString());
        verify(seatRepository, never()).save(any(Seat.class));
        verify(bookingRepository, never()).save(any(Booking.class));
    }

    @Test
    void expireBooking_otherBookingConfirmed_doesNotReleaseSeat() {
        LocalDateTime oldTime = LocalDateTime.now().minusMinutes(11);
        Booking pending = new Booking(1, 1, 10, "PENDING", oldTime, "key-exp-other-conf");
        pending.setLockToken("token-exp-other-conf");
        Seat bookedSeat = new Seat(1, 10, "A1", "BOOKED");

        when(bookingRepository.findByIdForUpdate(1)).thenReturn(Optional.of(pending));
        when(seatRepository.findByIdForUpdate(1)).thenReturn(Optional.of(bookedSeat));
        when(bookingRepository.existsBySeatIdAndStatusInAndIdNot(1, List.of("CONFIRMED", "PENDING"), 1))
                .thenReturn(true);
        when(bookingRepository.save(any(Booking.class))).thenAnswer(invocation -> invocation.getArgument(0));

        Booking result = bookingService.expireBooking(1);

        assertEquals("EXPIRED", result.getStatus());
        assertEquals("BOOKED", bookedSeat.getStatus());
        verify(seatLockService, never()).releaseLock(anyInt(), anyString());
        verify(seatRepository, never()).save(any(Seat.class));
        verify(bookingRepository).save(pending);
    }

    @Test
    void expireBooking_otherBookingPending_doesNotReleaseSeat() {
        LocalDateTime oldTime = LocalDateTime.now().minusMinutes(11);
        Booking pending = new Booking(1, 1, 10, "PENDING", oldTime, "key-exp-other-pend");
        pending.setLockToken("token-exp-other-pend");
        Seat bookedSeat = new Seat(1, 10, "A1", "BOOKED");

        when(bookingRepository.findByIdForUpdate(1)).thenReturn(Optional.of(pending));
        when(seatRepository.findByIdForUpdate(1)).thenReturn(Optional.of(bookedSeat));
        when(bookingRepository.existsBySeatIdAndStatusInAndIdNot(1, List.of("CONFIRMED", "PENDING"), 1))
                .thenReturn(true);
        when(bookingRepository.save(any(Booking.class))).thenAnswer(invocation -> invocation.getArgument(0));

        Booking result = bookingService.expireBooking(1);

        assertEquals("EXPIRED", result.getStatus());
        assertEquals("BOOKED", bookedSeat.getStatus());
        verify(seatLockService, never()).releaseLock(anyInt(), anyString());
        verify(seatRepository, never()).save(any(Seat.class));
        verify(bookingRepository).save(pending);
    }

    @Test
    void expireBooking_nullCreatedAt_noOtherActiveBooking_releasesSeat() {
        Booking pendingNullTime = new Booking(1, 1, 10, "PENDING", null, "key-exp-null-time");
        pendingNullTime.setLockToken("token-exp-null-time");
        Seat bookedSeat = new Seat(1, 10, "A1", "BOOKED");

        when(bookingRepository.findByIdForUpdate(1)).thenReturn(Optional.of(pendingNullTime));
        when(seatRepository.findByIdForUpdate(1)).thenReturn(Optional.of(bookedSeat));
        when(bookingRepository.existsBySeatIdAndStatusInAndIdNot(1, List.of("CONFIRMED", "PENDING"), 1))
                .thenReturn(false);
        when(bookingRepository.save(any(Booking.class))).thenAnswer(invocation -> invocation.getArgument(0));

        Booking result = bookingService.expireBooking(1);

        assertEquals("EXPIRED", result.getStatus());
        assertEquals("AVAILABLE", bookedSeat.getStatus());
        verify(seatLockService).releaseLock(1, "token-exp-null-time");
        verify(seatRepository).save(bookedSeat);
        verify(bookingRepository).save(pendingNullTime);
    }

    @Test
    void expireBooking_nullCreatedAt_otherBookingActive_doesNotReleaseSeat() {
        Booking pendingNullTime = new Booking(1, 1, 10, "PENDING", null, "key-exp-null-active");
        pendingNullTime.setLockToken("token-exp-null-active");
        Seat bookedSeat = new Seat(1, 10, "A1", "BOOKED");

        when(bookingRepository.findByIdForUpdate(1)).thenReturn(Optional.of(pendingNullTime));
        when(seatRepository.findByIdForUpdate(1)).thenReturn(Optional.of(bookedSeat));
        when(bookingRepository.existsBySeatIdAndStatusInAndIdNot(1, List.of("CONFIRMED", "PENDING"), 1))
                .thenReturn(true);
        when(bookingRepository.save(any(Booking.class))).thenAnswer(invocation -> invocation.getArgument(0));

        Booking result = bookingService.expireBooking(1);

        assertEquals("EXPIRED", result.getStatus());
        assertEquals("BOOKED", bookedSeat.getStatus());
        verify(seatLockService, never()).releaseLock(anyInt(), anyString());
        verify(seatRepository, never()).save(any(Seat.class));
        verify(bookingRepository).save(pendingNullTime);
    }

    @Test
    void expireBooking_seatBelongsToDifferentEvent_throws400AndDoesNotReleaseSeat() {
        Booking pending = new Booking(1, 1, 10, "PENDING", LocalDateTime.now().minusMinutes(15), "key-exp-mismatch");
        pending.setLockToken("token-exp-mismatch");
        Seat seatDifferentEvent = new Seat(1, 99, "A1", "BOOKED");

        when(bookingRepository.findByIdForUpdate(1)).thenReturn(Optional.of(pending));
        when(seatRepository.findByIdForUpdate(1)).thenReturn(Optional.of(seatDifferentEvent));

        ResponseStatusException ex = assertThrows(ResponseStatusException.class,
                () -> bookingService.expireBooking(1));

        assertEquals(400, ex.getStatusCode().value());
        assertTrue(ex.getReason().contains("Seat does not belong to this event"));
        assertEquals("PENDING", pending.getStatus());
        assertEquals("BOOKED", seatDifferentEvent.getStatus());
        verifyNoInteractions(seatLockService);
        verify(seatRepository, never()).save(any(Seat.class));
        verify(bookingRepository, never()).save(any(Booking.class));
    }

    // --- cancelBooking tests ---

    @Test
    void cancelBooking_pendingBooking_succeeds() {
        Booking pending = new Booking(1, 1, 10, "PENDING", null, "key-p");
        pending.setLockToken("token-cancel-p");
        Seat bookedSeat = new Seat(1, 10, "A1", "BOOKED");

        when(bookingRepository.findByIdForUpdate(1)).thenReturn(Optional.of(pending));
        when(seatRepository.findByIdForUpdate(1)).thenReturn(Optional.of(bookedSeat));

        Booking savedBooking = new Booking(1, 1, 10, "CANCELLED", null, "key-p");
        savedBooking.setLockToken("token-cancel-p");
        when(bookingRepository.save(any(Booking.class))).thenReturn(savedBooking);

        Booking result = bookingService.cancelBooking(1);

        assertEquals("CANCELLED", result.getStatus());
        assertEquals("AVAILABLE", bookedSeat.getStatus());
        verify(seatLockService).releaseLock(1, "token-cancel-p");
        verify(seatRepository).save(bookedSeat);
        verify(bookingRepository).save(pending);
    }

    @Test
    void cancelBooking_notFound_throws404() {
        when(bookingRepository.findByIdForUpdate(999)).thenReturn(Optional.empty());

        ResponseStatusException ex = assertThrows(ResponseStatusException.class,
                () -> bookingService.cancelBooking(999));

        assertEquals(404, ex.getStatusCode().value());
        assertTrue(ex.getReason().contains("Booking not found"));
        verify(seatRepository, never()).findByIdForUpdate(anyInt());
        verify(seatRepository, never()).save(any(Seat.class));
        verify(seatLockService, never()).releaseLock(anyInt(), anyString());
        verify(bookingRepository, never()).save(any(Booking.class));
    }

    @Test
    void cancelBooking_alreadyCancelled_throws409() {
        Booking cancelled = new Booking(1, 1, 10, "CANCELLED", null, "key-x");
        when(bookingRepository.findByIdForUpdate(1)).thenReturn(Optional.of(cancelled));

        ResponseStatusException ex = assertThrows(ResponseStatusException.class,
                () -> bookingService.cancelBooking(1));

        assertEquals(409, ex.getStatusCode().value());
        assertTrue(ex.getReason().contains("Booking is already cancelled"));
        verify(seatRepository, never()).findByIdForUpdate(anyInt());
        verify(seatRepository, never()).save(any(Seat.class));
        verify(seatLockService, never()).releaseLock(anyInt(), anyString());
        verify(bookingRepository, never()).save(any(Booking.class));
    }

    @Test
    void cancelBooking_confirmedBooking_throws409() {
        Booking confirmed = new Booking(1, 1, 10, "CONFIRMED", null, "key-c");
        Seat bookedSeat = new Seat(1, 10, "A1", "BOOKED");
        when(bookingRepository.findByIdForUpdate(1)).thenReturn(Optional.of(confirmed));

        ResponseStatusException ex = assertThrows(ResponseStatusException.class,
                () -> bookingService.cancelBooking(1));

        assertEquals(409, ex.getStatusCode().value());
        assertTrue(ex.getReason().contains("Cannot cancel a confirmed booking"));
        assertEquals("BOOKED", bookedSeat.getStatus());
        verify(seatRepository, never()).findByIdForUpdate(anyInt());
        verify(seatRepository, never()).save(any(Seat.class));
        verify(seatLockService, never()).releaseLock(anyInt(), anyString());
        verify(bookingRepository, never()).save(any(Booking.class));
    }

    @Test
    void cancelBooking_expiredBooking_throws409() {
        Booking expired = new Booking(1, 1, 10, "EXPIRED", null, "key-e");
        Seat bookedSeat = new Seat(1, 10, "A1", "BOOKED");
        when(bookingRepository.findByIdForUpdate(1)).thenReturn(Optional.of(expired));

        ResponseStatusException ex = assertThrows(ResponseStatusException.class,
                () -> bookingService.cancelBooking(1));

        assertEquals(409, ex.getStatusCode().value());
        assertTrue(ex.getReason().contains("Cannot cancel an expired booking"));
        assertEquals("BOOKED", bookedSeat.getStatus());
        verify(seatRepository, never()).findByIdForUpdate(anyInt());
        verify(seatRepository, never()).save(any(Seat.class));
        verify(seatLockService, never()).releaseLock(anyInt(), anyString());
        verify(bookingRepository, never()).save(any(Booking.class));
    }

    @Test
    void cancelBooking_confirmedBooking_doesNotChangeSeatStatus() {
        Booking confirmed = new Booking(1, 1, 10, "CONFIRMED", null, "key-c2");
        Seat bookedSeat = new Seat(1, 10, "A1", "BOOKED");

        when(bookingRepository.findByIdForUpdate(1)).thenReturn(Optional.of(confirmed));

        assertThrows(ResponseStatusException.class, () -> bookingService.cancelBooking(1));

        // Seat must remain BOOKED — never touched
        assertEquals("BOOKED", bookedSeat.getStatus());
        verify(seatRepository, never()).save(any(Seat.class));
        verify(seatLockService, never()).releaseLock(anyInt(), anyString());
    }

    @Test
    void cancelBooking_expiredBooking_doesNotChangeSeatStatus() {
        Booking expired = new Booking(1, 1, 10, "EXPIRED", null, "key-e2");
        Seat bookedSeat = new Seat(1, 10, "A1", "BOOKED");

        when(bookingRepository.findByIdForUpdate(1)).thenReturn(Optional.of(expired));

        assertThrows(ResponseStatusException.class, () -> bookingService.cancelBooking(1));

        // Seat must remain BOOKED — never touched
        assertEquals("BOOKED", bookedSeat.getStatus());
        verify(seatRepository, never()).save(any(Seat.class));
        verify(seatLockService, never()).releaseLock(anyInt(), anyString());
    }

    @Test
    void cancelBooking_seatNotBelongToEvent_throws400() {
        Booking pending = new Booking(1, 1, 10, "PENDING", null, "key-mismatch");
        Seat seatDifferentEvent = new Seat(1, 99, "A1", "BOOKED");

        when(bookingRepository.findByIdForUpdate(1)).thenReturn(Optional.of(pending));
        when(seatRepository.findByIdForUpdate(1)).thenReturn(Optional.of(seatDifferentEvent));

        ResponseStatusException ex = assertThrows(ResponseStatusException.class,
                () -> bookingService.cancelBooking(1));

        assertEquals(400, ex.getStatusCode().value());
        assertTrue(ex.getReason().contains("Seat does not belong to this event"));
        verify(seatLockService, never()).releaseLock(anyInt(), anyString());
        verify(seatRepository, never()).save(any(Seat.class));
        verify(bookingRepository, never()).save(any(Booking.class));
    }

    @Test
    void cancelBooking_seatNotFound_throws404() {
        Booking pending = new Booking(1, 1, 10, "PENDING", null, "key-p2");

        when(bookingRepository.findByIdForUpdate(1)).thenReturn(Optional.of(pending));
        when(seatRepository.findByIdForUpdate(1)).thenReturn(Optional.empty());

        ResponseStatusException ex = assertThrows(ResponseStatusException.class,
                () -> bookingService.cancelBooking(1));

        assertEquals(404, ex.getStatusCode().value());
        assertTrue(ex.getReason().contains("Seat not found"));
        verify(seatLockService, never()).releaseLock(anyInt(), anyString());
        verify(seatRepository, never()).save(any(Seat.class));
        verify(bookingRepository, never()).save(any(Booking.class));
    }

    @Test
    void cancelBooking_otherBookingConfirmed_doesNotReleaseSeat() {
        Booking pending = new Booking(1, 1, 10, "PENDING", null, "key-cancel-conf");
        pending.setLockToken("token-cancel-conf");
        Seat bookedSeat = new Seat(1, 10, "A1", "BOOKED");

        when(bookingRepository.findByIdForUpdate(1)).thenReturn(Optional.of(pending));
        when(seatRepository.findByIdForUpdate(1)).thenReturn(Optional.of(bookedSeat));
        when(bookingRepository.existsBySeatIdAndStatusInAndIdNot(1, List.of("CONFIRMED", "PENDING"), 1))
                .thenReturn(true);

        Booking savedBooking = new Booking(1, 1, 10, "CANCELLED", null, "key-cancel-conf");
        when(bookingRepository.save(any(Booking.class))).thenReturn(savedBooking);

        Booking result = bookingService.cancelBooking(1);

        assertEquals("CANCELLED", result.getStatus());
        assertEquals("BOOKED", bookedSeat.getStatus());
        verify(seatLockService, never()).releaseLock(anyInt(), anyString());
        verify(seatRepository, never()).save(any(Seat.class));
        verify(bookingRepository).save(pending);
    }

    @Test
    void cancelBooking_otherBookingPending_doesNotReleaseSeat() {
        Booking pending = new Booking(1, 1, 10, "PENDING", null, "key-cancel-pend");
        pending.setLockToken("token-cancel-pend");
        Seat bookedSeat = new Seat(1, 10, "A1", "BOOKED");

        when(bookingRepository.findByIdForUpdate(1)).thenReturn(Optional.of(pending));
        when(seatRepository.findByIdForUpdate(1)).thenReturn(Optional.of(bookedSeat));
        when(bookingRepository.existsBySeatIdAndStatusInAndIdNot(1, List.of("CONFIRMED", "PENDING"), 1))
                .thenReturn(true);

        Booking savedBooking = new Booking(1, 1, 10, "CANCELLED", null, "key-cancel-pend");
        when(bookingRepository.save(any(Booking.class))).thenReturn(savedBooking);

        Booking result = bookingService.cancelBooking(1);

        assertEquals("CANCELLED", result.getStatus());
        assertEquals("BOOKED", bookedSeat.getStatus());
        verify(seatLockService, never()).releaseLock(anyInt(), anyString());
        verify(seatRepository, never()).save(any(Seat.class));
        verify(bookingRepository).save(pending);
    }

    @Test
    void cancelBooking_noOtherActiveBooking_releasesSeat() {
        Booking pending = new Booking(1, 1, 10, "PENDING", null, "key-cancel-clean");
        pending.setLockToken("token-cancel-clean");
        Seat bookedSeat = new Seat(1, 10, "A1", "BOOKED");

        when(bookingRepository.findByIdForUpdate(1)).thenReturn(Optional.of(pending));
        when(seatRepository.findByIdForUpdate(1)).thenReturn(Optional.of(bookedSeat));
        when(bookingRepository.existsBySeatIdAndStatusInAndIdNot(1, List.of("CONFIRMED", "PENDING"), 1))
                .thenReturn(false);

        Booking savedBooking = new Booking(1, 1, 10, "CANCELLED", null, "key-cancel-clean");
        when(bookingRepository.save(any(Booking.class))).thenReturn(savedBooking);

        Booking result = bookingService.cancelBooking(1);

        assertEquals("CANCELLED", result.getStatus());
        assertEquals("AVAILABLE", bookedSeat.getStatus());
        verify(seatLockService).releaseLock(1, "token-cancel-clean");
        verify(seatRepository).save(bookedSeat);
        verify(bookingRepository).save(pending);
    }

    @Test
    void cancelBooking_legacyNullLockToken_doesNotDeleteRedisLock() {
        Booking legacyPending = new Booking(1, 1, 10, "PENDING", null, "key-legacy-cancel");
        Seat bookedSeat = new Seat(1, 10, "A1", "BOOKED");

        when(bookingRepository.findByIdForUpdate(1)).thenReturn(Optional.of(legacyPending));
        when(seatRepository.findByIdForUpdate(1)).thenReturn(Optional.of(bookedSeat));
        when(bookingRepository.existsBySeatIdAndStatusInAndIdNot(1, List.of("CONFIRMED", "PENDING"), 1))
                .thenReturn(false);
        when(bookingRepository.save(any(Booking.class))).thenAnswer(inv -> inv.getArgument(0));

        Booking result = bookingService.cancelBooking(1);

        assertEquals("CANCELLED", result.getStatus());
        assertEquals("AVAILABLE", bookedSeat.getStatus());
        verifyNoInteractions(seatLockService);
    }

    @Test
    void expireBooking_legacyNullLockToken_doesNotDeleteRedisLock() {
        Booking legacyPending = new Booking(1, 1, 10, "PENDING", LocalDateTime.now().minusMinutes(15), "key-legacy-exp");
        Seat bookedSeat = new Seat(1, 10, "A1", "BOOKED");

        when(bookingRepository.findByIdForUpdate(1)).thenReturn(Optional.of(legacyPending));
        when(seatRepository.findByIdForUpdate(1)).thenReturn(Optional.of(bookedSeat));
        when(bookingRepository.existsBySeatIdAndStatusInAndIdNot(1, List.of("CONFIRMED", "PENDING"), 1))
                .thenReturn(false);
        when(bookingRepository.save(any(Booking.class))).thenAnswer(inv -> inv.getArgument(0));

        Booking result = bookingService.expireBooking(1);

        assertEquals("EXPIRED", result.getStatus());
        assertEquals("AVAILABLE", bookedSeat.getStatus());
        verifyNoInteractions(seatLockService);
    }

    @Test
    void createBooking_reclaimsStaleTerminatedBookingToken_succeeds() {
        when(bookingRepository.findByIdempotencyKey("idem-key-1")).thenReturn(Optional.empty());
        when(seatRepository.findByIdForUpdate(1)).thenReturn(Optional.of(availableSeat));
        when(eventRepository.existsById(10)).thenReturn(true);
        when(seatLockService.acquireLock(1)).thenReturn(null);
        when(bookingRepository.existsBySeatIdAndStatusIn(1, List.of("CONFIRMED", "PENDING"))).thenReturn(false);
        when(seatLockService.getLockToken(1)).thenReturn("stale-terminated-token");
        when(bookingRepository.existsBySeatIdAndLockTokenAndStatusIn(
                1, "stale-terminated-token", List.of("CANCELLED", "EXPIRED"))).thenReturn(true);
        when(seatLockService.compareAndReplaceLock(1, "stale-terminated-token")).thenReturn("fresh-token-2");
        when(bookingRepository.saveAndFlush(any(Booking.class))).thenAnswer(inv -> inv.getArgument(0));

        Booking result = bookingService.createBooking(validBooking);

        assertEquals("PENDING", result.getStatus());
        assertEquals("fresh-token-2", result.getLockToken());
        verify(seatLockService).compareAndReplaceLock(1, "stale-terminated-token");
        verify(seatLockService, never()).releaseLock(anyInt(), anyString());
    }

    @Test
    void createBooking_activeForeignRedisToken_throws409WithoutReplacing() {
        when(bookingRepository.findByIdempotencyKey("idem-key-1")).thenReturn(Optional.empty());
        when(seatRepository.findByIdForUpdate(1)).thenReturn(Optional.of(availableSeat));
        when(eventRepository.existsById(10)).thenReturn(true);
        when(seatLockService.acquireLock(1)).thenReturn(null);
        when(bookingRepository.existsBySeatIdAndStatusIn(1, List.of("CONFIRMED", "PENDING"))).thenReturn(false);
        when(seatLockService.getLockToken(1)).thenReturn("foreign-owner-token");
        when(bookingRepository.existsBySeatIdAndLockTokenAndStatusIn(
                1, "foreign-owner-token", List.of("CANCELLED", "EXPIRED"))).thenReturn(false);

        ResponseStatusException ex = assertThrows(ResponseStatusException.class,
                () -> bookingService.createBooking(validBooking));

        assertEquals(409, ex.getStatusCode().value());
        verify(seatLockService, never()).compareAndReplaceLock(anyInt(), anyString());
    }
}
